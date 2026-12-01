#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "esp_err.h"

esp_err_t screen_init(void);
void screen_set_standby(bool standby);
void screen_status(const char *device, const char *title, const char *detail, const char *hint);
void screen_pairing(const char *device, const char *title, const char *detail, const char *hint, int battery);
bool screen_preview(const uint8_t *jpeg, size_t length, unsigned rotation, const char *result);
void screen_result(const char *result);
