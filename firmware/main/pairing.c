#include "pairing.h"

#include <stdatomic.h>
#include <stdio.h>
#include <string.h>
#include "esp_app_desc.h"
#include "esp_log.h"
#include "esp_random.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "host/ble_hs.h"
#include "host/ble_sm.h"
#include "host/ble_store.h"
#include "mbedtls/md.h"
#include "mbedtls/platform_util.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"

void ble_store_config_init(void);

static const char *TAG = "selfie_pairing";
static const ble_uuid128_t service_uuid = BLE_UUID128_INIT(
    0x01, 0x08, 0x0a, 0x5e, 0x4f, 0x94, 0x19, 0x9b, 0xb5, 0x41, 0xc2, 0x6b, 0x01, 0xa6, 0x7e, 0x25);
static const ble_uuid128_t config_uuid = BLE_UUID128_INIT(
    0x01, 0x08, 0x0a, 0x5e, 0x4f, 0x94, 0x19, 0x9b, 0xb5, 0x41, 0xc2, 0x6b, 0x02, 0xa6, 0x7e, 0x25);
static const ble_uuid128_t phone_uuid = BLE_UUID128_INIT(
    0x01, 0x08, 0x0a, 0x5e, 0x4f, 0x94, 0x19, 0x9b, 0xb5, 0x41, 0xc2, 0x6b, 0x03, 0xa6, 0x7e, 0x25);
static const ble_uuid128_t cancel_uuid = BLE_UUID128_INIT(
    0x01, 0x08, 0x0a, 0x5e, 0x4f, 0x94, 0x19, 0x9b, 0xb5, 0x41, 0xc2, 0x6b, 0x04, 0xa6, 0x7e, 0x25);
static const ble_uuid128_t firmware_uuid = BLE_UUID128_INIT(
    0x01, 0x08, 0x0a, 0x5e, 0x4f, 0x94, 0x19, 0x9b, 0xb5, 0x41, 0xc2, 0x6b, 0x05, 0xa6, 0x7e, 0x25);
static atomic_bool synchronized_host;
static atomic_bool wifi_session;
static atomic_int state;
static atomic_int passkey = -1;
static atomic_int connection = BLE_HS_CONN_HANDLE_NONE;
static QueueHandle_t configs;
static char name[14];
static selfie_config_t provisioned;
static portMUX_TYPE cancel_lock = portMUX_INITIALIZER_UNLOCKED;
static uint8_t cancel_token[CANCEL_TOKEN_BYTES];
static bool has_cancel_token;
static portMUX_TYPE usb_pair_lock = portMUX_INITIALIZER_UNLOCKED;
static int64_t usb_code_until;
static uint32_t usb_code;

static int gap_event(struct ble_gap_event *event, void *argument);

bool pairing_usb_offer(uint8_t address[6], uint32_t *code)
{
    if (!atomic_load(&synchronized_host) || atomic_load(&wifi_session)
            || atomic_load(&connection) != BLE_HS_CONN_HANDLE_NONE
            || ble_hs_id_copy_addr(BLE_ADDR_PUBLIC, address, NULL) != 0) return false;
    int64_t now = esp_timer_get_time();
    uint32_t candidate = esp_random() % 1000000;
    portENTER_CRITICAL(&usb_pair_lock);
    if (usb_code_until <= now) {
        usb_code = candidate;
        usb_code_until = now + 30000000;
    }
    *code = usb_code;
    portEXIT_CRITICAL(&usb_pair_lock);
    pairing_open();
    return true;
}

static uint32_t take_passkey(void)
{
    uint32_t result = esp_random() % 1000000;
    int64_t now = esp_timer_get_time();
    portENTER_CRITICAL(&usb_pair_lock);
    if (usb_code_until > now) result = usb_code;
    usb_code_until = 0;
    portEXIT_CRITICAL(&usb_pair_lock);
    return result;
}

static bool make_cancel_token(const uint8_t *key, uint8_t token[CANCEL_TOKEN_BYTES])
{
    static const uint8_t domain[] = "AI Passport cancel v1";
    uint8_t digest[32];
    int result = mbedtls_md_hmac(mbedtls_md_info_from_type(MBEDTLS_MD_SHA256), key, SELFIE_KEY_BYTES,
        domain, sizeof(domain) - 1, digest);
    if (result == 0) memcpy(token, digest, CANCEL_TOKEN_BYTES);
    mbedtls_platform_zeroize(digest, sizeof(digest));
    return result == 0;
}

static bool copy_cancel_token(uint8_t token[CANCEL_TOKEN_BYTES])
{
    portENTER_CRITICAL(&cancel_lock);
    bool available = has_cancel_token;
    if (available) memcpy(token, cancel_token, CANCEL_TOKEN_BYTES);
    portEXIT_CRITICAL(&cancel_lock);
    return available;
}

static bool is_authenticated(uint16_t conn)
{
    struct ble_gap_conn_desc description;
    return ble_gap_conn_find(conn, &description) == 0
        && description.sec_state.encrypted && description.sec_state.authenticated;
}

static void queue_config(const selfie_config_t *config)
{
    portENTER_CRITICAL(&cancel_lock);
    has_cancel_token = false;
    portEXIT_CRITICAL(&cancel_lock);
    atomic_store(&wifi_session, true);
    atomic_store(&passkey, -1);
    atomic_store(&state, PAIRING_WIFI);
    xQueueOverwrite(configs, config);
}

static int read_config(uint16_t conn, uint16_t attr, struct ble_gatt_access_ctxt *access, void *argument)
{
    if (access->op != BLE_GATT_ACCESS_OP_READ_CHR || !is_authenticated(conn)) {
        return BLE_ATT_ERR_INSUFFICIENT_AUTHEN;
    }
    if (atomic_load(&wifi_session) && provisioned.phone_port != 0) return BLE_ATT_ERR_UNLIKELY;

    bool is_new = !atomic_load(&wifi_session);
    if (is_new) {
        memset(&provisioned, 0, sizeof(provisioned));
        esp_fill_random(provisioned.key, sizeof(provisioned.key));
        memcpy(provisioned.ssid, name, sizeof(name));
        uint8_t random_password[9];
        esp_fill_random(random_password, sizeof(random_password));
        for (size_t i = 0; i < sizeof(random_password); ++i) {
            snprintf(provisioned.password + i * 2, 3, "%02x", random_password[i]);
        }
    }

    uint8_t payload[48] = {SELFIE_VERSION};
    memcpy(payload + 1, provisioned.key, SELFIE_KEY_BYTES);
    memcpy(payload + 17, provisioned.ssid, 13);
    memcpy(payload + 30, provisioned.password, 18);
    if (os_mbuf_append(access->om, payload, sizeof(payload)) != 0) return BLE_ATT_ERR_INSUFFICIENT_RES;

    if (is_new) queue_config(&provisioned);
    return 0;
}

static int write_phone_config(uint16_t conn, uint16_t attr, struct ble_gatt_access_ctxt *access, void *argument)
{
    if (access->op != BLE_GATT_ACCESS_OP_WRITE_CHR || !is_authenticated(conn)) {
        return BLE_ATT_ERR_INSUFFICIENT_AUTHEN;
    }
    if (atomic_load(&wifi_session)) return BLE_ATT_ERR_UNLIKELY;
    enum { HEADER = 5 + SELFIE_KEY_BYTES };
    uint8_t data[HEADER + 32 + 63];
    uint16_t length;
    if (ble_hs_mbuf_to_flat(access->om, data, sizeof(data), &length) != 0 || length < HEADER
        || data[0] != SELFIE_VERSION) return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
    uint8_t ssid = data[1];
    uint8_t password = data[2];
    uint16_t port = (uint16_t)data[3] << 8 | data[4];
    if (ssid == 0 || ssid > 32 || password < 8 || password > 63 || length != HEADER + ssid + password
        || port < 1024 || memchr(data + HEADER, 0, ssid + password) != NULL) {
        return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
    }
    uint8_t previous[CANCEL_TOKEN_BYTES];
    uint8_t incoming[CANCEL_TOKEN_BYTES];
    if (copy_cancel_token(previous) && make_cancel_token(data + 5, incoming)
        && memcmp(previous, incoming, sizeof(previous)) == 0) return BLE_ATT_ERR_UNLIKELY;
    memset(&provisioned, 0, sizeof(provisioned));
    provisioned.phone_port = port;
    memcpy(provisioned.key, data + 5, SELFIE_KEY_BYTES);
    memcpy(provisioned.ssid, data + HEADER, ssid);
    memcpy(provisioned.password, data + HEADER + ssid, password);
    queue_config(&provisioned);
    return 0;
}

static int read_firmware(uint16_t conn, uint16_t attr, struct ble_gatt_access_ctxt *access, void *argument)
{
    if (access->op != BLE_GATT_ACCESS_OP_READ_CHR || !is_authenticated(conn)) {
        return BLE_ATT_ERR_INSUFFICIENT_AUTHEN;
    }
    const esp_app_desc_t *app = esp_app_get_description();
    uint8_t payload[1 + sizeof(app->version)] = {SELFIE_VERSION};
    size_t version_length = strnlen(app->version, sizeof(app->version));
    memcpy(payload + 1, app->version, version_length);
    return os_mbuf_append(access->om, payload, 1 + version_length) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
}

static const struct ble_gatt_svc_def services[] = {
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = &service_uuid.u,
        .characteristics = (const struct ble_gatt_chr_def[]) {
            {
                .uuid = &config_uuid.u,
                .access_cb = read_config,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_READ_ENC | BLE_GATT_CHR_F_READ_AUTHEN,
                .min_key_size = 16,
            },
            {
                .uuid = &phone_uuid.u,
                .access_cb = write_phone_config,
                .flags = BLE_GATT_CHR_F_WRITE | BLE_GATT_CHR_F_WRITE_ENC | BLE_GATT_CHR_F_WRITE_AUTHEN,
                .min_key_size = 16,
            },
            {
                .uuid = &firmware_uuid.u,
                .access_cb = read_firmware,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_READ_ENC | BLE_GATT_CHR_F_READ_AUTHEN,
                .min_key_size = 16,
            },
            {0},
        },
    },
    {0},
};

void pairing_open(void)
{
    if (!atomic_load(&synchronized_host) || atomic_load(&wifi_session)
            || atomic_load(&connection) != BLE_HS_CONN_HANDLE_NONE || ble_gap_adv_active()) return;
    const struct ble_hs_adv_fields fields = {
        .flags = BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP,
        .uuids128 = &service_uuid,
        .num_uuids128 = 1,
        .uuids128_is_complete = 1,
    };
    struct ble_gap_adv_params params = {
        .conn_mode = BLE_GAP_CONN_MODE_UND,
        .disc_mode = BLE_GAP_DISC_MODE_GEN,
        .itvl_min = 160,
        .itvl_max = 240,
    };
    int rc = ble_gap_adv_set_fields(&fields);
    if (rc == 0) {
        uint8_t service_data[16 + CANCEL_TOKEN_BYTES];
        struct ble_hs_adv_fields response = {0};
        if (copy_cancel_token(service_data + 16)) {
            memcpy(service_data, cancel_uuid.value, 16);
            response.svc_data_uuid128 = service_data;
            response.svc_data_uuid128_len = sizeof(service_data);
        }
        int response_error = ble_gap_adv_rsp_set_fields(&response);
        if (response_error != 0) ESP_LOGW(TAG, "Cannot update scan response (%d)", response_error);
        atomic_store(&state, PAIRING_ADVERTISING);
        rc = ble_gap_adv_start(BLE_OWN_ADDR_PUBLIC, NULL, BLE_HS_FOREVER, &params, gap_event, NULL);
    }
    if (rc != 0) {
        atomic_store(&state, PAIRING_IDLE);
        ESP_LOGW(TAG, "Cannot advertise (%d)", rc);
    }
}

void pairing_cancel(void)
{
    int handle = atomic_load(&connection);
    if (handle != BLE_HS_CONN_HANDLE_NONE) ble_gap_terminate(handle, BLE_ERR_REM_USER_CONN_TERM);
}

void pairing_finish(const uint8_t *cancelled_key)
{
    uint8_t ended[CANCEL_TOKEN_BYTES];
    if (cancelled_key != NULL && make_cancel_token(cancelled_key, ended)) {
        portENTER_CRITICAL(&cancel_lock);
        memcpy(cancel_token, ended, sizeof(ended));
        has_cancel_token = true;
        portEXIT_CRITICAL(&cancel_lock);
    }
    atomic_store(&wifi_session, false);
    if (atomic_load(&connection) == BLE_HS_CONN_HANDLE_NONE) pairing_open();
    else pairing_cancel();
}

static int gap_event(struct ble_gap_event *event, void *argument)
{
    switch (event->type) {
        case BLE_GAP_EVENT_CONNECT:
            if (event->connect.status != 0) {
                pairing_open();
                break;
            }
            atomic_store(&connection, event->connect.conn_handle);
            atomic_store(&state, PAIRING_BLUETOOTH);
            break;
        case BLE_GAP_EVENT_DISCONNECT:
            atomic_store(&connection, BLE_HS_CONN_HANDLE_NONE);
            atomic_store(&passkey, -1);
            memset(&provisioned, 0, sizeof(provisioned));
            if (!atomic_load(&wifi_session)) pairing_open();
            break;
        case BLE_GAP_EVENT_ADV_COMPLETE:
            if (atomic_load(&state) == PAIRING_ADVERTISING) atomic_store(&state, PAIRING_IDLE);
            break;
        case BLE_GAP_EVENT_PASSKEY_ACTION: {
            if (event->passkey.params.action != BLE_SM_IOACT_DISP) break;
            struct ble_sm_io action = {
                .action = BLE_SM_IOACT_DISP,
                .passkey = take_passkey(),
            };
            atomic_store(&passkey, (int)action.passkey);
            if (ble_sm_inject_io(event->passkey.conn_handle, &action) != 0) pairing_cancel();
            break;
        }
        case BLE_GAP_EVENT_ENC_CHANGE:
            if (event->enc_change.status != 0) pairing_cancel();
            break;
        case BLE_GAP_EVENT_REPEAT_PAIRING: {
            struct ble_gap_conn_desc peer;
            if (ble_gap_conn_find(event->repeat_pairing.conn_handle, &peer) != 0) {
                return BLE_GAP_REPEAT_PAIRING_IGNORE;
            }
            // The replacement must still pass the new on-screen passkey challenge.
            ble_store_util_delete_peer(&peer.peer_id_addr);
            return BLE_GAP_REPEAT_PAIRING_RETRY;
        }
        default:
            break;
    }
    return 0;
}

static void host_reset(int reason)
{
    atomic_store(&synchronized_host, false);
    atomic_store(&connection, BLE_HS_CONN_HANDLE_NONE);
    atomic_store(&state, PAIRING_IDLE);
    atomic_store(&passkey, -1);
    ESP_LOGW(TAG, "BLE host reset (%d)", reason);
}

static void host_sync(void)
{
    uint8_t address[6];
    if (ble_hs_id_copy_addr(BLE_ADDR_PUBLIC, address, NULL) != 0) {
        ESP_LOGE(TAG, "Cannot read the public BLE address");
        return;
    }
    snprintf(name, sizeof(name), "Passport-%02X%02X", address[1], address[0]);
    ble_svc_gap_device_name_set(name);
    atomic_store(&synchronized_host, true);
    pairing_open();
}

static void host_task(void *argument)
{
    nimble_port_run();
    nimble_port_freertos_deinit();
}

esp_err_t pairing_init(void)
{
    configs = xQueueCreate(1, sizeof(selfie_config_t));
    if (configs == NULL) return ESP_ERR_NO_MEM;
    esp_err_t error = nimble_port_init();
    if (error != ESP_OK) return error;
    ble_hs_cfg.reset_cb = host_reset;
    ble_hs_cfg.sync_cb = host_sync;
    ble_hs_cfg.store_status_cb = ble_store_util_status_rr;
    ble_hs_cfg.sm_io_cap = BLE_HS_IO_DISPLAY_ONLY;
    ble_hs_cfg.sm_bonding = 1;
    ble_hs_cfg.sm_mitm = 1;
    ble_hs_cfg.sm_sc = 1;
    ble_hs_cfg.sm_our_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;
    ble_hs_cfg.sm_their_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;
    ble_svc_gap_init();
    ble_svc_gatt_init();
    if (ble_gatts_count_cfg(services) != 0 || ble_gatts_add_svcs(services) != 0) return ESP_FAIL;
    ble_store_config_init();
    nimble_port_freertos_init(host_task);
    return ESP_OK;
}

pairing_state_t pairing_state(void)
{
    return atomic_load(&state);
}

int pairing_passkey(void)
{
    return atomic_load(&passkey);
}

const char *pairing_name(void)
{
    return atomic_load(&synchronized_host) ? name : "Passport";
}

bool pairing_take_config(selfie_config_t *config)
{
    return xQueueReceive(configs, config, 0) == pdTRUE;
}
