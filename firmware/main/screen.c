#include "screen.h"

#include <stdio.h>
#include <string.h>
#include "bsp_display.h"
#include "bsp_pins.h"
#include "esp_attr.h"
#include "esp_lcd_panel_io.h"
#include "esp_lcd_panel_ops.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "tjpgd.h"
#include "ui_font_zh.h"
#include "wire.h"

enum { ROWS = 16, MAX_ROWS = 32, RESULT_X = 39, RESULT_BOTTOM = 52, RESULT_HEIGHT = 29, BRIGHTNESS = 62 };
_Static_assert(BSP_LCD_H % ROWS == 0, "LCD strips must fill the frame");
_Static_assert(JD_FORMAT == 0, "The MCU renderer expects TJpgDec RGB888 output");

#define RGB565_BE(r, g, b) __builtin_bswap16((uint16_t)(((r) & 0xf8) << 8 | ((g) & 0xfc) << 3 | ((b) >> 3)))
#define BACKGROUND RGB565_BE(0x19, 0x17, 0x20)
#define PANEL RGB565_BE(0x29, 0x25, 0x36)
#define TEXT RGB565_BE(0xf3, 0xed, 0xf5)
#define MUTED RGB565_BE(0xce, 0xc3, 0xd2)
#define ACCENT RGB565_BE(0xff, 0xb5, 0x93)

static DMA_ATTR uint16_t strip[BSP_LCD_H * MAX_ROWS];
static _Alignas(4) uint8_t jpeg_work[4096];
static uint16_t columns[BSP_LCD_H];
static SemaphoreHandle_t transfer_done;
static int strip_top;
static int strip_rows;
static int view_width = BSP_LCD_W;
static int view_height = BSP_LCD_H;
static unsigned panel_rotation;
static bool in_standby;

static const char alphabet[] = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ-./:%?";
static const uint8_t glyphs[][5] = {
    {0x3e,0x51,0x49,0x45,0x3e}, {0,0x42,0x7f,0x40,0}, {0x42,0x61,0x51,0x49,0x46},
    {0x21,0x41,0x45,0x4b,0x31}, {0x18,0x14,0x12,0x7f,0x10}, {0x27,0x45,0x45,0x45,0x39},
    {0x3c,0x4a,0x49,0x49,0x30}, {1,0x71,9,5,3}, {0x36,0x49,0x49,0x49,0x36},
    {6,0x49,0x49,0x29,0x1e}, {0x7e,0x11,0x11,0x11,0x7e}, {0x7f,0x49,0x49,0x49,0x36},
    {0x3e,0x41,0x41,0x41,0x22}, {0x7f,0x41,0x41,0x22,0x1c}, {0x7f,0x49,0x49,0x49,0x41},
    {0x7f,9,9,9,1}, {0x3e,0x41,0x49,0x49,0x7a}, {0x7f,8,8,8,0x7f},
    {0,0x41,0x7f,0x41,0}, {0x20,0x40,0x41,0x3f,1}, {0x7f,8,0x14,0x22,0x41},
    {0x7f,0x40,0x40,0x40,0x40}, {0x7f,2,0x0c,2,0x7f}, {0x7f,4,8,0x10,0x7f},
    {0x3e,0x41,0x41,0x41,0x3e}, {0x7f,9,9,9,6}, {0x3e,0x41,0x51,0x21,0x5e},
    {0x7f,9,0x19,0x29,0x46}, {0x46,0x49,0x49,0x49,0x31}, {1,1,0x7f,1,1},
    {0x3f,0x40,0x40,0x40,0x3f}, {0x1f,0x20,0x40,0x20,0x1f}, {0x3f,0x40,0x38,0x40,0x3f},
    {0x63,0x14,8,0x14,0x63}, {7,8,0x70,8,7}, {0x61,0x51,0x49,0x45,0x43},
    {8,8,8,8,8}, {0,0x60,0x60,0,0}, {0x20,0x10,8,4,2}, {0,0x36,0x36,0,0},
    {0x63,0x13,8,0x64,0x63}, {2,1,0x51,9,6},
};
_Static_assert(sizeof(glyphs) / sizeof(glyphs[0]) == sizeof(alphabet) - 1, "Font mapping");

static bool lcd_done(esp_lcd_panel_io_handle_t io, esp_lcd_panel_io_event_data_t *event, void *argument)
{
    BaseType_t wake = pdFALSE;
    xSemaphoreGiveFromISR(transfer_done, &wake);
    return wake == pdTRUE;
}

esp_err_t screen_init(void)
{
    esp_err_t err = bsp_display_init();
    if (err != ESP_OK) return err;
    transfer_done = xSemaphoreCreateBinary();
    if (transfer_done == NULL) return ESP_ERR_NO_MEM;
    esp_lcd_panel_io_callbacks_t callbacks = {.on_color_trans_done = lcd_done};
    err = esp_lcd_panel_io_register_event_callbacks(bsp_display_io(), &callbacks, NULL);
    if (err != ESP_OK) return err;
    return ESP_OK;
}

static void orient_panel(unsigned rotation)
{
    if (panel_rotation == rotation) return;
    bool landscape = (rotation & 1) != 0;
    esp_lcd_panel_handle_t panel = bsp_display_panel();
    ESP_ERROR_CHECK(esp_lcd_panel_swap_xy(panel, landscape));
    ESP_ERROR_CHECK(esp_lcd_panel_mirror(panel, rotation >= 2, rotation == 1 || rotation == 2));
    panel_rotation = rotation;
    view_width = landscape ? BSP_LCD_H : BSP_LCD_W;
    view_height = landscape ? BSP_LCD_W : BSP_LCD_H;
}

void screen_set_standby(bool standby)
{
    if (in_standby == standby) return;
    esp_lcd_panel_handle_t panel = bsp_display_panel();
    esp_err_t result;
    if (standby) {
        bsp_display_backlight(0);
        result = esp_lcd_panel_disp_on_off(panel, false);
        if (result == ESP_OK) result = esp_lcd_panel_disp_sleep(panel, true);
    } else {
        result = esp_lcd_panel_disp_sleep(panel, false);
        if (result == ESP_OK) result = esp_lcd_panel_disp_on_off(panel, true);
        bsp_display_backlight(BRIGHTNESS);
    }
    in_standby = standby;
    if (result != ESP_OK) ESP_LOGW("passport_screen", "LCD standby transition failed: %s", esp_err_to_name(result));
    else ESP_LOGI("passport_screen", "%s", standby ? "Display entered standby" : "Display woke");
}

static void send_strip(int left, int right)
{
    ESP_ERROR_CHECK(esp_lcd_panel_draw_bitmap(bsp_display_panel(), left, strip_top,
        right, strip_top + strip_rows, strip));
    ESP_ERROR_CHECK(xSemaphoreTake(transfer_done, pdMS_TO_TICKS(250)) == pdTRUE ? ESP_OK : ESP_ERR_TIMEOUT);
}

static void send_region(int left, int right)
{
    const int width = right - left;
    for (int row = 0; row < strip_rows; ++row) {
        memmove(strip + row * width, strip + row * view_width + left, width * sizeof(strip[0]));
    }
    send_strip(left, right);
}

static void rectangle(int x, int y, int width, int height, uint16_t color)
{
    int first = y < strip_top ? strip_top : y;
    int limit = y + height < strip_top + strip_rows ? y + height : strip_top + strip_rows;
    for (int row = first; row < limit; ++row) {
        uint16_t *line = &strip[(row - strip_top) * view_width];
        for (int column = x; column < x + width; ++column) line[column] = color;
    }
}

static uint16_t next_character(const unsigned char **cursor)
{
    const unsigned char *p = *cursor;
    ++*cursor;
    if (*p < 0x80) return *p;
    // This UI's non-ASCII characters are three-byte UTF-8 in the BMP.
    if ((p[0] & 0xf0) == 0xe0 && (p[1] & 0xc0) == 0x80 && (p[2] & 0xc0) == 0x80) {
        *cursor += 2;
        return ((p[0] & 0x0f) << 12) | ((p[1] & 0x3f) << 6) | (p[2] & 0x3f);
    }
    return '?';
}

static int advance(uint16_t character, int height)
{
    if (character == ' ') return height / 3;
    return character < 0x80 ? height * 6 / 8 : height + 2;
}

static const uint16_t *chinese_bitmap(uint16_t character)
{
    for (size_t i = 0; i < sizeof(ui_font_zh) / sizeof(ui_font_zh[0]); ++i) {
        if (ui_font_zh[i].character == character) return ui_font_zh[i].rows;
    }
    return NULL;
}

static void draw_text(const char *text, int y, int height, uint16_t color, bool right_aligned)
{
    if (text == NULL || y + height <= strip_top || y >= strip_top + strip_rows) return;
    const unsigned char *cursor = (const unsigned char *)text;
    int width = 0;
    while (*cursor) width += advance(next_character(&cursor), height);
    int x = right_aligned ? view_width - 23 - width : (view_width - width) / 2;
    if (x < 0) return;
    cursor = (const unsigned char *)text;
    int first = y < strip_top ? strip_top - y : 0;
    int limit = strip_top + strip_rows - y;
    if (limit > height) limit = height;
    while (*cursor) {
        uint16_t character = next_character(&cursor);
        int step = advance(character, height);
        if (character != ' ') {
            const uint16_t *chinese = character >= 0x80 ? chinese_bitmap(character) : NULL;
            if (character >= 'a' && character <= 'z') character -= 'a' - 'A';
            const char *latin = character < 0x80 ? strchr(alphabet, character) : NULL;
            const uint8_t *bitmap = glyphs[(latin ? latin : strchr(alphabet, '?')) - alphabet];
            int ink = chinese != NULL ? height : height * 5 / 8;
            for (int row = first; row < limit; ++row) {
                uint16_t *destination = strip + (y + row - strip_top) * view_width + x;
                for (int column = 0; column < ink; ++column) {
                    bool set = chinese != NULL
                        ? (chinese[row * 16 / height] & (0x8000u >> (column * 16 / height))) != 0
                        : (bitmap[column * 5 / ink] & (1u << (row * 7 / height))) != 0;
                    if (set) destination[column] = color;
                }
            }
        }
        x += step;
    }
}

static void centered(const char *text, int y, int height, uint16_t color)
{
    draw_text(text, y, height, color, false);
}

static void draw_status(const char *device, const char *title, const char *detail, const char *hint,
                        const char *battery)
{
    orient_panel(0);
    strip_rows = ROWS;
    for (strip_top = 0; strip_top < BSP_LCD_H; strip_top += ROWS) {
        rectangle(0, strip_top, BSP_LCD_W, ROWS, BACKGROUND);
        rectangle(14, 92, BSP_LCD_W - 28, 113, PANEL);
        centered("自拍屏", 38, 21, TEXT);
        centered(device, 66, 12, MUTED);
        centered(title, 116, 24, ACCENT);
        centered(detail, 158, 18, TEXT);
        if (battery != NULL) {
            draw_text(battery, 24, 13, TEXT, true);
            centered(hint, 184, 14, MUTED);
            centered("上键短按或长按旋转", 215, 14, TEXT);
            centered("下键短按拍照 长按反向旋转", 237, 14, TEXT);
            centered("短按确定键打开相机", 259, 14, TEXT);
            centered("长按确定键结束投屏", 281, 14, TEXT);
        } else {
            centered(hint, 267, 16, MUTED);
        }
        send_strip(0, BSP_LCD_W);
    }
}

void screen_status(const char *device, const char *title, const char *detail, const char *hint)
{
    draw_status(device, title, detail, hint, NULL);
    bsp_display_backlight(BRIGHTNESS);
}

void screen_pairing(const char *device, const char *title, const char *detail, const char *hint, int battery)
{
    char charge[24];
    if (battery < 0 || battery > 100) snprintf(charge, sizeof(charge), "电量 --%%");
    else snprintf(charge, sizeof(charge), "电量 %d%%", battery);
    draw_status(device, title, detail, hint, charge);
}

static void paint_result(const char *result)
{
    const int y = view_height - RESULT_BOTTOM;
    rectangle(RESULT_X, y, view_width - 2 * RESULT_X, RESULT_HEIGHT, BACKGROUND);
    centered(result, y + 6, 17, ACCENT);
}

void screen_result(const char *result)
{
    strip_top = view_height - RESULT_BOTTOM;
    strip_rows = RESULT_HEIGHT;
    paint_result(result);
    send_region(RESULT_X, view_width - RESULT_X);
}

typedef struct {
    const uint8_t *input;
    size_t remaining;
    const char *result;
    int draw_left;
    int draw_top;
    int draw_width;
    int draw_height;
    int rows_drawn;
    int next_x;
} jpeg_frame_t;

static size_t read_jpeg(JDEC *decoder, uint8_t *buffer, size_t amount)
{
    jpeg_frame_t *frame = decoder->device;
    if (amount > frame->remaining) amount = frame->remaining;
    if (buffer != NULL && amount != 0) memcpy(buffer, frame->input, amount);
    frame->input += amount;
    frame->remaining -= amount;
    return amount;
}

static int ceil_scale(int value, int source, int target)
{
    return (value * target + source - 1) / source;
}

static void send_preview_strip(const char *result)
{
    if (result != NULL) paint_result(result);
    send_strip(0, view_width);
}

static void black_preview_rows(int top, int bottom, const char *result)
{
    for (strip_top = top; strip_top < bottom; strip_top += strip_rows) {
        int remaining = bottom - strip_top;
        strip_rows = remaining < ROWS ? remaining : ROWS;
        memset(strip, 0, strip_rows * view_width * sizeof(strip[0]));
        send_preview_strip(result);
    }
}

// TJpgDec from the pinned esp_jpeg component delivers MCU blocks in row order.
// Assemble one scaled MCU row in the LCD DMA buffer, then release it to the panel.
static int draw_jpeg_block(JDEC *decoder, void *bitmap, JRECT *region)
{
    jpeg_frame_t *frame = decoder->device;
    if (region->right >= decoder->width || region->bottom >= decoder->height
        || region->left > region->right || region->top > region->bottom) return 0;
    int x0 = ceil_scale(region->left, decoder->width, frame->draw_width);
    int x1 = ceil_scale(region->right + 1, decoder->width, frame->draw_width);
    int y0 = ceil_scale(region->top, decoder->height, frame->draw_height);
    int y1 = ceil_scale(region->bottom + 1, decoder->height, frame->draw_height);
    if (y1 - y0 > MAX_ROWS || frame->rows_drawn != y0 || frame->next_x != x0) return 0;
    if (x0 == 0 && frame->draw_width != view_width) {
        memset(strip, 0, (y1 - y0) * view_width * sizeof(strip[0]));
    }
    const uint8_t *rgb = bitmap;
    int source_stride = (region->right - region->left + 1) * 3;
    for (int y = y0; y < y1; ++y) {
        int input_y = y * decoder->height / frame->draw_height - region->top;
        const uint8_t *row = rgb + input_y * source_stride;
        uint16_t *destination = strip + (y - y0) * view_width + frame->draw_left;
        for (int x = x0; x < x1; ++x) {
            const uint8_t *pixel = row + (columns[x] - region->left) * 3;
            destination[x] = RGB565_BE(pixel[0], pixel[1], pixel[2]);
        }
    }
    frame->next_x = x1;
    if (x1 == frame->draw_width) {
        strip_top = frame->draw_top + y0;
        strip_rows = y1 - y0;
        send_preview_strip(frame->result);
        frame->rows_drawn = y1;
        frame->next_x = 0;
    }
    return 1;
}

bool screen_preview(const uint8_t *jpeg, size_t length, unsigned rotation, const char *result)
{
    jpeg_frame_t frame = {.input = jpeg, .remaining = length, .result = result};
    JDEC decoder;
    if (jd_prepare(&decoder, read_jpeg, jpeg_work, sizeof(jpeg_work), &frame) != JDR_OK
        || decoder.width == 0 || decoder.height == 0
        || decoder.width > SELFIE_MAX_JPEG_EDGE || decoder.height > SELFIE_MAX_JPEG_EDGE
        || (decoder.width != SELFIE_MAX_JPEG_EDGE && decoder.height != SELFIE_MAX_JPEG_EDGE)) return false;
    orient_panel(rotation);
    frame.draw_width = view_width;
    frame.draw_height = view_height;
    if (decoder.width * view_height > decoder.height * view_width) {
        frame.draw_height = decoder.height * view_width / decoder.width;
    } else {
        frame.draw_width = decoder.width * view_height / decoder.height;
    }
    frame.draw_left = (view_width - frame.draw_width) / 2;
    frame.draw_top = (view_height - frame.draw_height) / 2;
    for (int x = 0; x < frame.draw_width; ++x) columns[x] = x * decoder.width / frame.draw_width;
    black_preview_rows(0, frame.draw_top, result);
    if (jd_decomp(&decoder, draw_jpeg_block, 0) != JDR_OK || frame.rows_drawn != frame.draw_height) return false;
    black_preview_rows(frame.draw_top + frame.draw_height, view_height, result);
    return true;
}
