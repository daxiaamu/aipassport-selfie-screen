#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>
#include "bsp_battery.h"
#include "bsp_button.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"
#include "nvs_flash.h"
#include "pairing.h"
#include "preview.h"
#include "record.h"
#include "screen.h"
#include "wire.h"

static const char *TAG = "passport_selfie";
enum {
    FIRST_CONNECT_MS = 38000,
    RECONNECT_MS = 45000,
    SESSION_IDLE_MS = 22000,
    SCREEN_IDLE_MS = 30000,
    BATTERY_REFRESH_MS = 10000,
};
static QueueHandle_t buttons;

typedef enum {
    BUTTON_SHUTTER, BUTTON_PAIR, BUTTON_END, BUTTON_WAKE, BUTTON_ROTATE, BUTTON_ROTATE_BACK,
} button_action_t;

static void on_button(bsp_btn_t button, bsp_btn_ev_t event, void *argument)
{
    static bool up_held, down_held;
    button_action_t action;
    if (button == BSP_BTN_UP || button == BSP_BTN_DOWN) {
        bool *held = button == BSP_BTN_UP ? &up_held : &down_held;
        // Resolve the shutter on release, after long presses have been consumed.
        if (event == BSP_BTN_PRESS) {
            *held = false;
            action = BUTTON_WAKE;
        } else if (event == BSP_BTN_LONG) {
            *held = true;
            action = button == BSP_BTN_UP ? BUTTON_ROTATE : BUTTON_ROTATE_BACK;
        } else if (event == BSP_BTN_RELEASE && !*held) action = BUTTON_SHUTTER;
        else return;
    } else if (button == BSP_BTN_OK && event == BSP_BTN_LONG) action = BUTTON_END;
    else if (button == BSP_BTN_OK && event == BSP_BTN_CLICK) action = BUTTON_PAIR;
    else if (event == BSP_BTN_PRESS) action = BUTTON_WAKE;
    else return;
    xQueueSend(buttons, &action, 0);
}

static int64_t now_ms(void)
{
    return esp_timer_get_time() / 1000;
}

static int wait_for_phone(int listener, int64_t deadline, bool reconnecting)
{
    while (now_ms() < deadline) {
        button_action_t button;
        while (xQueueReceive(buttons, &button, 0) == pdTRUE) {
            if (button == BUTTON_END || (reconnecting && button == BUTTON_PAIR)) return -1;
        }
        int available = preview_available(listener, 60);
        if (available > 0) return preview_accept(listener);
        if (available < 0) break;
    }
    return -1;
}

static void show_waiting_for_preview(bool module_mode)
{
    screen_status(pairing_name(), "已连接", "等待手机画面",
        module_mode ? "确定键打开相机" : "请在手机上打开自拍屏");
}

typedef struct {
    bool can_resume;
    bool module_mode;
    bool open_camera;
    bool authenticated;
    bool ended;
    bool cancelled;
} preview_session_state_t;

static void send_end(record_session_t *session)
{
    const struct timeval timeout = {.tv_usec = 250000};
    (void)setsockopt(session->fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
    (void)setsockopt(session->fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    if (!record_send(session, MSG_END, 0)) return;
    const int64_t deadline = now_ms() + 400;
    int remaining;
    while ((remaining = deadline - now_ms()) > 0 && preview_available(session->fd, remaining) > 0) {
        uint8_t *message;
        size_t size;
        if (!record_read(session, &message, &size) || (size == 1 && message[0] == MSG_GOODBYE)) return;
    }
}

static void stream(record_session_t *session, preview_session_state_t *state, unsigned *rotation)
{
    uint8_t *message;
    size_t size;
    if (!record_read(session, &message, &size) || size != 2 || message[0] != MSG_HELLO
        || message[1] != SELFIE_VERSION || !record_send(session, MSG_READY, SELFIE_VERSION)) return;

    state->authenticated = true;
    show_waiting_for_preview(state->module_mode);
    if (state->open_camera) {
        if (!record_send(session, MSG_OPEN_CAMERA, 0)) return;
        state->open_camera = false;
    }
    int64_t idle_until = now_ms() + SESSION_IDLE_MS;
    int64_t last_frame = 0;
    int64_t photo_deadline = 0;
    int64_t result_deadline = 0;
    uint8_t shutter_id = 0;
    const char *result = NULL;
    bool have_preview = false;

    while (now_ms() < idle_until) {
        int64_t now = now_ms();
        bool redraw = false;
        if (photo_deadline && now >= photo_deadline) {
            photo_deadline = 0;
            result = "请重试";
            result_deadline = now + 1800;
            redraw = true;
        }
        if (result_deadline && now >= result_deadline) {
            result = NULL;
            result_deadline = 0;
            redraw = true;
        }
        if (have_preview && now - last_frame > 3500) {
            have_preview = false;
            show_waiting_for_preview(state->module_mode);
        }

        button_action_t button;
        while (xQueueReceive(buttons, &button, 0) == pdTRUE) {
            if (button == BUTTON_END) {
                state->ended = true;
                state->cancelled = true;
                send_end(session);
                return;
            }
            if (button == BUTTON_PAIR && state->module_mode) {
                if (!record_send(session, MSG_OPEN_CAMERA, 0)) return;
                continue;
            }
            if (button == BUTTON_ROTATE || button == BUTTON_ROTATE_BACK) {
                *rotation = (*rotation + (button == BUTTON_ROTATE ? 1u : 3u)) % 4;
                continue;
            }
            if (button != BUTTON_SHUTTER || photo_deadline != 0 || !have_preview) continue;
            if (!record_send(session, MSG_SHUTTER, ++shutter_id)) return;
            photo_deadline = now + 9000;
            result_deadline = 0;
            result = "正在拍照";
            redraw = true;
        }

        int available = preview_available(session->fd, redraw ? 0 : 35);
        if (available < 0) break;
        if (available > 0) {
            if (!record_read(session, &message, &size)) break;
            idle_until = now_ms() + SESSION_IDLE_MS;
            switch (message[0]) {
                case MSG_FRAME:
                    if (size <= 2) return;
                    if (screen_preview(message + 2, size - 2, *rotation, result)) {
                        last_frame = now_ms();
                        have_preview = true;
                        redraw = false;
                    }
                    if (!record_send(session, MSG_FRAME_DONE, message[1])) return;
                    break;
                case MSG_CAPTURE_RESULT:
                    if (size != 3 || message[2] > CAPTURE_TRIGGERED) return;
                    if (photo_deadline && message[1] == shutter_id) {
                        photo_deadline = 0;
                        result = message[2] == CAPTURE_SAVED ? "照片已保存"
                            : message[2] == CAPTURE_TRIGGERED ? "已触发快门" : "请重试";
                        result_deadline = now_ms() + 1800;
                        redraw = true;
                    }
                    break;
                case MSG_KEEPALIVE:
                    if (size == 2 && message[1] == CAP_RECONNECT) state->can_resume = true;
                    else if (size != 1) return;
                    if (!record_send(session, MSG_KEEPALIVE, CAP_STOCK_SHUTTER | CAP_RECONNECT
                        | (state->can_resume ? CAP_RECONNECT_ACTIVE : 0)
                        | (state->module_mode ? CAP_SCREEN_MODULE : 0))) return;
                    break;
                case MSG_GOODBYE:
                    if (size == 1) state->ended = true;
                    return;
                default:
                    return;
            }
        }
        if (redraw && have_preview && result != NULL) screen_result(result);
    }
}

static void run_preview(const selfie_config_t *config)
{
    screen_status(pairing_name(), "连接 Wi-Fi", "请在手机上确认", "长按确定键取消");
    esp_err_t result = preview_start(config);
    if (result == ESP_OK) {
        int listener = preview_listen();
        if (listener >= 0) {
            int64_t deadline = now_ms() + FIRST_CONNECT_MS;
            unsigned rotation = 0;
            bool resuming = false;
            int peer;
            while ((peer = wait_for_phone(listener, deadline, resuming)) >= 0) {
                record_session_t session;
                preview_session_state_t state = {.can_resume = resuming};
                if (resuming) {
                    if (record_resume(&session, peer, config->key)) {
                        stream(&session, &state, &rotation);
                        record_close(&session);
                    } else {
                        close(peer);
                    }
                } else {
                    if (record_init(&session, peer, config->key)) stream(&session, &state, &rotation);
                    record_close(&session);
                }
                if (state.ended || !state.can_resume) break;
                if (state.authenticated) {
                    deadline = now_ms() + RECONNECT_MS;
                    screen_status(pairing_name(), "正在重连", "请保持手机应用打开", "确定键重新配对");
                }
                resuming = true;
            }
            close(listener);
        }
    } else {
        ESP_LOGW(TAG, "Cannot start preview Wi-Fi (%s)", esp_err_to_name(result));
        screen_status(pairing_name(), "Wi-Fi 不可用", "请重新配对", "确定键重试");
        vTaskDelay(pdMS_TO_TICKS(1000));
    }
    preview_stop();
    pairing_finish(NULL);
}

static void run_phone_preview(const selfie_config_t *config)
{
    screen_status(pairing_name(), "正在连接", "手机本地热点", "长按确定键取消");
    esp_err_t error = preview_start_phone(config);
    bool cancelled = false;
    if (error == ESP_OK) {
        int64_t deadline = now_ms() + FIRST_CONNECT_MS;
        unsigned rotation = 0;
        bool open_camera = false;
        while (now_ms() < deadline) {
            button_action_t button;
            if (xQueueReceive(buttons, &button, 0) == pdTRUE) {
                if (button == BUTTON_END) {
                    cancelled = true;
                    break;
                }
                if (button == BUTTON_PAIR) open_camera = true;
            }
            int fd = preview_connect_phone(config->phone_port);
            if (fd >= 0) {
                record_session_t session;
                preview_session_state_t state = {
                    .can_resume = true, .module_mode = true, .open_camera = open_camera,
                };
                if (record_phone(&session, fd, config->key)) {
                    stream(&session, &state, &rotation);
                    record_close(&session);
                } else {
                    close(fd);
                }
                open_camera = state.open_camera;
                if (state.ended) {
                    cancelled = state.cancelled;
                    break;
                }
                if (state.authenticated) {
                    deadline = now_ms() + RECONNECT_MS;
                    screen_status(pairing_name(), "正在重连", "手机本地热点", "长按确定键取消");
                }
            }
            vTaskDelay(pdMS_TO_TICKS(250));
        }
    } else {
        ESP_LOGW(TAG, "Cannot join phone hotspot (%s)", esp_err_to_name(error));
        screen_status(pairing_name(), "Wi-Fi 不可用", "请重新碰一碰", "请检查手机热点");
        vTaskDelay(pdMS_TO_TICKS(1000));
    }
    preview_stop();
    pairing_finish(cancelled ? config->key : NULL);
}

static void show_pairing(pairing_state_t state, int passkey, int battery)
{
    if (passkey >= 0) {
        char code[7];
        snprintf(code, sizeof(code), "%06u", (unsigned)passkey % 1000000);
        screen_pairing(pairing_name(), "蓝牙配对码", code, "请在手机上输入", battery);
    } else if (state == PAIRING_BLUETOOTH) {
        screen_pairing(pairing_name(), "正在配对", "请查看手机", "长按确定键取消", battery);
    } else if (state == PAIRING_ADVERTISING) {
        screen_pairing(pairing_name(), "碰一碰投屏", "将手机贴近胸牌", "首次使用请先绑定", battery);
    } else if (state == PAIRING_IDLE) {
        screen_pairing(pairing_name(), "等待配对", "按确定键开始", NULL, battery);
    }
}

void app_main(void)
{
    ESP_ERROR_CHECK(screen_init());
    screen_status("AI Passport", "正在启动", NULL, NULL);
    ESP_ERROR_CHECK(nvs_flash_init());
    ESP_ERROR_CHECK(preview_init());
    buttons = xQueueCreate(8, sizeof(button_action_t));
    ESP_ERROR_CHECK(buttons == NULL ? ESP_ERR_NO_MEM : ESP_OK);
    ESP_ERROR_CHECK(bsp_button_init(on_button, NULL));
    esp_err_t battery_result = bsp_battery_init();
    if (battery_result != ESP_OK) ESP_LOGW(TAG, "Battery gauge unavailable: %s", esp_err_to_name(battery_result));
    ESP_ERROR_CHECK(pairing_init());
    usb_pairing_start();

    selfie_config_t config;
    pairing_state_t shown = PAIRING_WIFI;
    int shown_code = -1;
    int battery = -1;
    bool standby = false;
    int64_t screen_until = now_ms() + SCREEN_IDLE_MS;
    int64_t read_battery_at = 0;
    int64_t end_pairing = 0;
    for (;;) {
        if (pairing_take_config(&config)) {
            screen_set_standby(false);
            standby = false;
            if (config.phone_port != 0) run_phone_preview(&config);
            else run_preview(&config);
            memset(&config, 0, sizeof(config));
            shown = PAIRING_WIFI;
            shown_code = -1;
            screen_until = now_ms() + SCREEN_IDLE_MS;
            read_battery_at = 0;
        }

        pairing_state_t next = pairing_state();
        int code = pairing_passkey();
        int64_t now = now_ms();
        if (shown != next && next == PAIRING_BLUETOOTH) end_pairing = now + 57000;
        if (next == PAIRING_BLUETOOTH || (shown == PAIRING_BLUETOOTH && next != shown)) {
            screen_until = now + SCREEN_IDLE_MS;
            if (standby) {
                screen_set_standby(false);
                standby = false;
                read_battery_at = 0;
            }
        }
        if (!standby && now >= screen_until && (next == PAIRING_IDLE || next == PAIRING_ADVERTISING)) {
            screen_set_standby(true);
            standby = true;
        }
        if (!standby && next != PAIRING_WIFI) {
            bool redraw = shown != next || shown_code != code;
            if (now >= read_battery_at) {
                int current_battery = bsp_battery_percent();
                redraw = redraw || current_battery != battery;
                battery = current_battery;
                read_battery_at = now + BATTERY_REFRESH_MS;
            }
            shown = next;
            shown_code = code;
            if (redraw) show_pairing(next, code, battery);
        }
        if (next == PAIRING_BLUETOOTH && now >= end_pairing) pairing_cancel();
        button_action_t button;
        if (xQueueReceive(buttons, &button, pdMS_TO_TICKS(100)) == pdTRUE) {
            screen_until = now_ms() + SCREEN_IDLE_MS;
            if (standby) {
                screen_set_standby(false);
                standby = false;
                shown = PAIRING_WIFI;
                read_battery_at = 0;
            }
            if (button == BUTTON_PAIR) pairing_open();
            else if (button == BUTTON_END) pairing_cancel();
        }
    }
}
