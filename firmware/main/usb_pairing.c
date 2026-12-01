#include "pairing.h"

#include <stdio.h>
#include <string.h>
#include "driver/usb_serial_jtag.h"
#include "driver/usb_serial_jtag_vfs.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

static const char request_prefix[] = "PASSPORT-PAIR ";
enum { NONCE_LENGTH = 32 };

static void respond(char *line)
{
    const char *nonce = line + sizeof(request_prefix) - 1;
    if (strncmp(line, request_prefix, sizeof(request_prefix) - 1) != 0
            || strlen(nonce) != NONCE_LENGTH || strspn(nonce, "0123456789abcdef") != NONCE_LENGTH) return;

    uint8_t address[6];
    uint32_t code;
    if (!pairing_usb_offer(address, &code)) return;
    char reply[80];
    int size = snprintf(reply, sizeof(reply),
        "\nPASSPORT-PAIR %s %02X:%02X:%02X:%02X:%02X:%02X %06u\n",
        nonce, address[5], address[4], address[3], address[2], address[1], address[0], (unsigned)code);
    if (size > 0 && size < sizeof(reply)) {
        usb_serial_jtag_write_bytes(reply, size, pdMS_TO_TICKS(250));
    }
}

static void usb_pairing_task(void *argument)
{
    char line[sizeof(request_prefix) + NONCE_LENGTH];
    size_t used = 0;
    bool overflow = false;
    for (;;) {
        char bytes[64];
        int count = usb_serial_jtag_read_bytes(bytes, sizeof(bytes), portMAX_DELAY);
        for (int i = 0; i < count; ++i) {
            if (bytes[i] == '\n') {
                if (!overflow) {
                    line[used] = 0;
                    if (used == sizeof(line) - 1) respond(line);
                }
                used = 0;
                overflow = false;
            } else if (used < sizeof(line) - 1) {
                line[used++] = bytes[i];
            } else {
                overflow = true;
            }
        }
    }
}

void usb_pairing_start(void)
{
    usb_serial_jtag_driver_config_t config = USB_SERIAL_JTAG_DRIVER_CONFIG_DEFAULT();
    if (usb_serial_jtag_driver_install(&config) != ESP_OK) {
        ESP_LOGW("passport_usb", "USB pairing serial driver unavailable");
        return;
    }
    usb_serial_jtag_vfs_use_driver();
    if (xTaskCreate(usb_pairing_task, "passport_usb_pair", 3072, NULL, 4, NULL) != pdPASS) {
        ESP_LOGW("passport_usb", "Could not start USB pairing task");
    }
}
