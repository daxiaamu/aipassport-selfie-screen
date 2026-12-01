#include "preview.h"

#include <errno.h>
#include <fcntl.h>
#include <stdatomic.h>
#include <string.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <unistd.h>
#include "esp_event.h"
#include "esp_netif.h"
#include "esp_netif_net_stack.h"
#include "esp_wifi.h"
#include "lwip/dhcp.h"

static bool started;
static esp_netif_t *station;
static atomic_bool station_active;
static atomic_bool station_has_ip;

static void station_event(void *arg, esp_event_base_t base, int32_t event, void *data)
{
    if (!atomic_load(&station_active)) return;
    if (base == IP_EVENT && event == IP_EVENT_STA_GOT_IP) {
        atomic_store(&station_has_ip, true);
    } else if (base == WIFI_EVENT && (event == WIFI_EVENT_STA_START || event == WIFI_EVENT_STA_DISCONNECTED)) {
        atomic_store(&station_has_ip, false);
        esp_wifi_connect();
    }
}

esp_err_t preview_init(void)
{
    esp_err_t err = esp_netif_init();
    if (err != ESP_OK) return err;
    err = esp_event_loop_create_default();
    if (err != ESP_OK) return err;
    station = esp_netif_create_default_wifi_sta();
    if (station == NULL || esp_netif_create_default_wifi_ap() == NULL) return ESP_ERR_NO_MEM;
    err = esp_event_handler_register(WIFI_EVENT, ESP_EVENT_ANY_ID, station_event, NULL);
    if (err != ESP_OK) return err;
    return esp_event_handler_register(IP_EVENT, IP_EVENT_STA_GOT_IP, station_event, NULL);
}

esp_err_t preview_start(const selfie_config_t *config)
{
    wifi_init_config_t init = WIFI_INIT_CONFIG_DEFAULT();
    esp_err_t err = esp_wifi_init(&init);
    if (err != ESP_OK) return err;
    started = true;

    wifi_config_t settings = {0};
    settings.ap.ssid_len = strlen(config->ssid);
    memcpy(settings.ap.ssid, config->ssid, settings.ap.ssid_len);
    memcpy(settings.ap.password, config->password, sizeof(config->password));
    settings.ap.channel = 6;
    settings.ap.max_connection = 1;
    settings.ap.authmode = WIFI_AUTH_WPA2_PSK;
    settings.ap.beacon_interval = 100;
    settings.ap.pmf_cfg.capable = true;

    err = esp_wifi_set_storage(WIFI_STORAGE_RAM);
    if (err == ESP_OK) err = esp_wifi_set_mode(WIFI_MODE_AP);
    if (err == ESP_OK) err = esp_wifi_set_config(WIFI_IF_AP, &settings);
    if (err == ESP_OK) err = esp_wifi_start();
    return err;
}

esp_err_t preview_start_phone(const selfie_config_t *config)
{
    wifi_init_config_t init = WIFI_INIT_CONFIG_DEFAULT();
    esp_err_t err = esp_wifi_init(&init);
    if (err != ESP_OK) return err;
    started = true;

    wifi_config_t settings = {0};
    memcpy(settings.sta.ssid, config->ssid, strlen(config->ssid));
    memcpy(settings.sta.password, config->password, sizeof(settings.sta.password));
    settings.sta.threshold.authmode = WIFI_AUTH_WPA2_PSK;
    settings.sta.pmf_cfg.capable = true;
    err = esp_wifi_set_storage(WIFI_STORAGE_RAM);
    if (err == ESP_OK) err = esp_wifi_set_mode(WIFI_MODE_STA);
    if (err == ESP_OK) err = esp_wifi_set_config(WIFI_IF_STA, &settings);
    if (err == ESP_OK) err = esp_wifi_set_ps(WIFI_PS_NONE);
    if (err == ESP_OK) {
        atomic_store(&station_active, true);
        err = esp_wifi_start();
    }
    return err;
}

void preview_stop(void)
{
    if (!started) return;
    atomic_store(&station_active, false);
    atomic_store(&station_has_ip, false);
    esp_wifi_stop();
    esp_wifi_deinit();
    started = false;
}

int preview_listen(void)
{
    int fd = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (fd < 0) return -1;
    int reuse = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &reuse, sizeof(reuse));
    struct sockaddr_in address = {
        .sin_family = AF_INET,
        .sin_port = htons(SELFIE_PORT),
        .sin_addr.s_addr = htonl(INADDR_ANY),
    };
    if (bind(fd, (struct sockaddr *)&address, sizeof(address)) == 0 && listen(fd, 1) == 0) return fd;
    close(fd);
    return -1;
}

static int set_stream_options(int fd)
{
    if (fd < 0) return -1;
    int enabled = 1;
    struct timeval timeout = { .tv_sec = 6 };
    if (setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &enabled, sizeof(enabled)) == 0
        && setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) == 0
        && setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout)) == 0) return fd;
    close(fd);
    return -1;
}

int preview_accept(int listener)
{
    return set_stream_options(accept(listener, NULL, NULL));
}

static esp_err_t get_dhcp_server(void *argument)
{
    struct netif *interface = esp_netif_get_netif_impl(station);
    const struct dhcp *dhcp = interface == NULL ? NULL : netif_dhcp_data(interface);
    if (dhcp == NULL || !IP_IS_V4(&dhcp->server_ip_addr)) return ESP_ERR_NOT_FOUND;
    *(uint32_t *)argument = ip4_addr_get_u32(ip_2_ip4(&dhcp->server_ip_addr));
    return ESP_OK;
}

int preview_connect_phone(uint16_t port)
{
    esp_netif_ip_info_t info;
    if (!atomic_load(&station_has_ip) || esp_netif_get_ip_info(station, &info) != ESP_OK) return -1;
    uint32_t ip = info.gw.addr;
    if (ip == 0 && esp_netif_tcpip_exec(get_dhcp_server, &ip) != ESP_OK) return -1;
    if (ip == 0) return -1;
    int fd = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (fd < 0) return -1;
    if (fcntl(fd, F_SETFL, O_NONBLOCK) < 0) {
        close(fd);
        return -1;
    }
    struct sockaddr_in address = {
        .sin_family = AF_INET,
        .sin_port = htons(port),
        .sin_addr.s_addr = ip,
    };
    int result = connect(fd, (struct sockaddr *)&address, sizeof(address));
    if (result < 0 && errno == EINPROGRESS) {
        fd_set writable;
        FD_ZERO(&writable);
        FD_SET(fd, &writable);
        struct timeval wait = {.tv_sec = 1};
        int error = 0;
        socklen_t length = sizeof(error);
        if (select(fd + 1, NULL, &writable, NULL, &wait) == 1
            && getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &length) == 0 && error == 0) result = 0;
    }
    if (result == 0 && fcntl(fd, F_SETFL, 0) == 0) return set_stream_options(fd);
    close(fd);
    return -1;
}

int preview_available(int fd, int timeout_ms)
{
    fd_set pending;
    FD_ZERO(&pending);
    FD_SET(fd, &pending);
    struct timeval span = {.tv_sec = timeout_ms / 1000, .tv_usec = (timeout_ms % 1000) * 1000};
    return select(fd + 1, &pending, NULL, NULL, &span);
}
