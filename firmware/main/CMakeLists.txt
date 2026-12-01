idf_component_register(
    SRCS "main.c" "pairing.c" "preview.c" "screen.c" "record.c" "usb_pairing.c"
    INCLUDE_DIRS "."
    PRIV_REQUIRES passport_bsp bt esp_app_format esp_driver_usb_serial_jtag esp_wifi esp_netif esp_event esp_timer nvs_flash mbedtls lwip
)
