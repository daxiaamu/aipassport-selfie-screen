#include "record.h"

#include <sys/socket.h>
#include <string.h>
#include <unistd.h>
#include "esp_random.h"
#include "mbedtls/md.h"
#include "mbedtls/platform_util.h"

enum { TAG_SIZE = 16, HEADER_SIZE = 4, MAX_MESSAGE = SELFIE_MAX_JPEG + 2 };

// One socket owner and one frame at a time. Decryption writes behind the ciphertext.
static uint8_t packet[8 + MAX_MESSAGE + TAG_SIZE];

static void sequence_nonce(uint8_t nonce[12], uint8_t direction, uint64_t sequence)
{
    nonce[0] = nonce[1] = nonce[2] = 0;
    nonce[3] = direction;
    for (int i = 11; i >= 4; --i) {
        nonce[i] = (uint8_t)sequence;
        sequence >>= 8;
    }
}

bool record_init(record_session_t *session, int fd, const uint8_t key[SELFIE_KEY_BYTES])
{
    session->fd = fd;
    session->received = 0;
    session->sent = 0;
    mbedtls_gcm_init(&session->gcm);
    return mbedtls_gcm_setkey(&session->gcm, MBEDTLS_CIPHER_ID_AES, key, SELFIE_KEY_BYTES * 8) == 0;
}

void record_close(record_session_t *session)
{
    close(session->fd);
    mbedtls_gcm_free(&session->gcm);
}

static bool read_exact(int fd, uint8_t *output, size_t size)
{
    while (size != 0) {
        int received = recv(fd, output, size, 0);
        if (received <= 0) return false;
        output += received;
        size -= received;
    }
    return true;
}

static bool write_exact(int fd, const uint8_t *input, size_t size)
{
    while (size != 0) {
        int sent = send(fd, input, size, 0);
        if (sent <= 0) return false;
        input += sent;
        size -= sent;
    }
    return true;
}

static bool record_with_nonce(record_session_t *session, int fd, const uint8_t key[SELFIE_KEY_BYTES],
    bool board_connects_first)
{
    static const uint8_t domain[] = "AI Passport reconnect v1";
    enum { NONCE_SIZE = 16 };
    uint8_t transcript[sizeof(domain) - 1 + NONCE_SIZE * 2];
    uint8_t *client = transcript + sizeof(domain) - 1;
    uint8_t *server = client + NONCE_SIZE;
    memcpy(transcript, domain, sizeof(domain) - 1);
    esp_fill_random(server, NONCE_SIZE);
    if (board_connects_first) {
        if (!write_exact(fd, server, NONCE_SIZE) || !read_exact(fd, client, NONCE_SIZE)) return false;
    } else if (!read_exact(fd, client, NONCE_SIZE) || !write_exact(fd, server, NONCE_SIZE)) {
        return false;
    }

    uint8_t derived[32];
    int status = mbedtls_md_hmac(mbedtls_md_info_from_type(MBEDTLS_MD_SHA256), key, SELFIE_KEY_BYTES,
        transcript, sizeof(transcript), derived);
    bool ready = status == 0 && record_init(session, fd, derived);
    mbedtls_platform_zeroize(derived, sizeof(derived));
    if (status == 0 && !ready) mbedtls_gcm_free(&session->gcm);
    return ready;
}

bool record_resume(record_session_t *session, int fd, const uint8_t key[SELFIE_KEY_BYTES])
{
    return record_with_nonce(session, fd, key, false);
}

bool record_phone(record_session_t *session, int fd, const uint8_t key[SELFIE_KEY_BYTES])
{
    return record_with_nonce(session, fd, key, true);
}

bool record_read(record_session_t *session, uint8_t **message, size_t *size)
{
    uint8_t header[HEADER_SIZE];
    if (!read_exact(session->fd, header, sizeof(header))) return false;
    uint32_t length = (uint32_t)header[0] << 24 | (uint32_t)header[1] << 16
        | (uint32_t)header[2] << 8 | header[3];
    if (length <= TAG_SIZE || length > MAX_MESSAGE + TAG_SIZE) return false;

    uint8_t *encrypted = packet + 8;
    if (!read_exact(session->fd, encrypted, length)) return false;
    uint8_t nonce[12];
    sequence_nonce(nonce, 1, session->received++);
    size_t payload_length = length - TAG_SIZE;
    int result = mbedtls_gcm_auth_decrypt(&session->gcm, payload_length, nonce, sizeof(nonce),
        header, sizeof(header), encrypted + payload_length, TAG_SIZE, encrypted, packet);
    if (result != 0) return false;
    *message = packet;
    *size = payload_length;
    return true;
}

bool record_send(record_session_t *session, uint8_t operation, uint8_t value)
{
    const uint8_t message[] = {operation, value};
    uint8_t wire[HEADER_SIZE + sizeof(message) + TAG_SIZE] = {0, 0, 0, sizeof(message) + TAG_SIZE};
    uint8_t nonce[12];
    sequence_nonce(nonce, 2, session->sent++);
    int result = mbedtls_gcm_crypt_and_tag(&session->gcm, MBEDTLS_GCM_ENCRYPT, sizeof(message),
        nonce, sizeof(nonce), wire, HEADER_SIZE, message, wire + HEADER_SIZE, TAG_SIZE,
        wire + HEADER_SIZE + sizeof(message));
    if (result != 0) return false;
    return write_exact(session->fd, wire, sizeof(wire));
}
