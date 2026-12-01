#pragma once

#include "esp_err.h"
#include "pairing.h"

esp_err_t preview_init(void);
esp_err_t preview_start(const selfie_config_t *config);
esp_err_t preview_start_phone(const selfie_config_t *config);
void preview_stop(void);
int preview_listen(void);
int preview_accept(int listener);
int preview_available(int socket, int timeout_ms);
int preview_connect_phone(uint16_t port);
