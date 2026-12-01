idf_component_register(
    SRCS "src/bsp_display.c" "src/bsp_button.c" "src/bsp_battery.c"
    INCLUDE_DIRS "include"
    REQUIRES esp_lcd esp_driver_gpio esp_driver_ledc esp_driver_spi
    PRIV_REQUIRES esp_adc esp_timer esp_driver_i2c
)
