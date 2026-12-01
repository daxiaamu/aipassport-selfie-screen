#pragma once

#include <stdbool.h>
#include <stdint.h>
#include "esp_err.h"
#include "wire.h"

typedef struct {
    unsigned char key[SELFIE_KEY_BYTES];
    char ssid[33];
    char password[64];
    uint16_t phone_port;
} selfie_config_t;

typedef enum {
    PAIRING_IDLE,
    PAIRING_ADVERTISING,
    PAIRING_BLUETOOTH,
    PAIRING_WIFI,
} pairing_state_t;

esp_err_t pairing_init(void);
void usb_pairing_start(void);
bool pairing_usb_offer(uint8_t address[6], uint32_t *code);
void pairing_open(void);
void pairing_cancel(void);
void pairing_finish(const uint8_t *cancelled_key);
pairing_state_t pairing_state(void);
int pairing_passkey(void);
const char *pairing_name(void);
bool pairing_take_config(selfie_config_t *config);
