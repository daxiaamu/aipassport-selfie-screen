#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "mbedtls/gcm.h"
#include "wire.h"

typedef struct {
    int fd;
    uint64_t sent;
    uint64_t received;
    mbedtls_gcm_context gcm;
} record_session_t;

bool record_init(record_session_t *session, int fd, const uint8_t key[SELFIE_KEY_BYTES]);
bool record_resume(record_session_t *session, int fd, const uint8_t key[SELFIE_KEY_BYTES]);
bool record_phone(record_session_t *session, int fd, const uint8_t key[SELFIE_KEY_BYTES]);
void record_close(record_session_t *session);
bool record_read(record_session_t *session, uint8_t **message, size_t *size);
bool record_send(record_session_t *session, uint8_t operation, uint8_t value);
