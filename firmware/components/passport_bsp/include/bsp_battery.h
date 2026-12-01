#pragma once

#include "esp_err.h"

esp_err_t bsp_battery_init(void);
// 0–100, 或在电量计缺失、未就绪时返回 -1。
int bsp_battery_percent(void);
