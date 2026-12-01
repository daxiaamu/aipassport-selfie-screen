#include "bsp_battery.h"

#include "bsp_pins.h"
#include "driver/i2c_master.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

enum {
    CW_VOLTAGE = 0x02,
    CW_SOC = 0x04,
    CW_MODE = 0x08,
    CW_SLEEP = 0xf0,
    CW_RESTART = 0x30,
    CW_ACTIVE = 0x00,
    TRANSFER_TIMEOUT_MS = 40,
};

static i2c_master_dev_handle_t gauge;

static esp_err_t read_registers(uint8_t reg, uint8_t *values, size_t count)
{
    return i2c_master_transmit_receive(gauge, &reg, 1, values, count, TRANSFER_TIMEOUT_MS);
}

esp_err_t bsp_battery_init(void)
{
    if (gauge != NULL) return ESP_OK;
    i2c_master_bus_handle_t bus;
    const i2c_master_bus_config_t config = {
        .i2c_port = BSP_I2C_PORT,
        .sda_io_num = BSP_I2C_SDA,
        .scl_io_num = BSP_I2C_SCL,
        .clk_source = I2C_CLK_SRC_DEFAULT,
        .glitch_ignore_cnt = 7,
        .flags.enable_internal_pullup = true,
    };
    esp_err_t result = i2c_new_master_bus(&config, &bus);
    if (result != ESP_OK) return result;
    const i2c_device_config_t device = {
        .dev_addr_length = I2C_ADDR_BIT_LEN_7,
        .device_address = BSP_I2C_CW2017_ADDR,
        .scl_speed_hz = 100000,
    };
    result = i2c_master_bus_add_device(bus, &device, &gauge);
    if (result == ESP_OK) {
        uint8_t mode;
        result = read_registers(CW_MODE, &mode, 1);
        if (result == ESP_OK && (mode & 0xf0) == CW_SLEEP) {
            const uint8_t restart[] = {CW_MODE, CW_RESTART};
            const uint8_t active[] = {CW_MODE, CW_ACTIVE};
            result = i2c_master_transmit(gauge, restart, sizeof(restart), TRANSFER_TIMEOUT_MS);
            if (result == ESP_OK) {
                vTaskDelay(pdMS_TO_TICKS(20));
                result = i2c_master_transmit(gauge, active, sizeof(active), TRANSFER_TIMEOUT_MS);
            }
        }
        if (result == ESP_OK) return ESP_OK;
        i2c_master_bus_rm_device(gauge);
        gauge = NULL;
    }
    i2c_del_master_bus(bus);
    return result;
}

int bsp_battery_percent(void)
{
    uint8_t reading[3];
    if (gauge == NULL || read_registers(CW_VOLTAGE, reading, sizeof(reading)) != ESP_OK) return -1;
    unsigned raw = (((unsigned)reading[0] << 8) | reading[1]) & 0x3fff;
    unsigned millivolts = raw * 3125 / 10000;
    return millivolts >= 2500 && reading[CW_SOC - CW_VOLTAGE] <= 100 ? reading[CW_SOC - CW_VOLTAGE] : -1;
}
