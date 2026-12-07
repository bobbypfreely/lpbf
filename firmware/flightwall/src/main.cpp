#include <Arduino.h>
#include <WiFi.h>
#include <WiFiUdp.h>
#include <WebServer.h>
#include <ESP32-HUB75-MatrixPanel-I2S-DMA.h>

const char* ap_ssid = "FlightWall-Mini";
const char* ap_pass = "12345678";

MatrixPanel_I2S_DMA *dma_display = nullptr;
WebServer server(80);
WiFiUDP udp;
uint8_t udpBuf[1500];

String bannerText = "FLIGHTWALL MINI\nLAUNCHPAD GRID";
int brightness = 255;
int mode = 7; // 7 = Launchpad 8x8 Grid with Idle White
uint16_t textColor = 0x07FF;
uint16_t solidColor = 0xF800;
uint16_t padGrid[8][8];
uint8_t drops[128];

uint16_t idlePadColor() { return dma_display->color565(18, 18, 22); }
uint16_t gridLineColor() { return dma_display->color565(45, 45, 55); }

uint16_t parseHexColor(String hex) {
  hex.trim();
  if (hex.startsWith("#")) hex.remove(0, 1);
  long rgb = strtol(hex.c_str(), NULL, 16);
  if (rgb == 0) return idlePadColor();
  return dma_display->color565((rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF);
}

void drawPad(int r, int c, uint16_t col) {
  if (r < 0 || r > 7 || c < 0 || c > 7) return;
  padGrid[r][c] = col;
  int x0 = 32 + c * 8;
  int y0 = r * 8;
  dma_display->drawRect(x0, y0, 8, 8, gridLineColor());
  dma_display->fillRect(x0 + 1, y0 + 1, 6, 6, col);
}

void resetIdleGrid() {
  uint16_t idle = idlePadColor();
  for (int r = 0; r < 8; r++)
    for (int c = 0; c < 8; c++)
      padGrid[r][c] = idle;
}

void redrawFullGrid() {
  dma_display->fillScreen(0);
  for (int r = 0; r < 8; r++)
    for (int c = 0; c < 8; c++)
      drawPad(r, c, padGrid[r][c]);
  dma_display->drawFastVLine(96, 0, 64, gridLineColor());
  dma_display->drawFastHLine(32, 63, 65, gridLineColor());
}

void handleRoot() {
  String html = "<html><body style=background:#111;color:#eee;font-family:monospace;padding:20px>";
  html += "<h2>FlightWall Mini (Launchpad 8x8)</h2><form action=/set method=post>";
  html += "Mode: <select name=mode>";
  html += "<option value=7" + String(mode==7?" selected":"") + ">Launchpad 8x8 Grid (Idle White)</option>";
  html += "<option value=0" + String(mode==0?" selected":"") + ">Banner + Multi-Line Text</option>";
  html += "<option value=1" + String(mode==1?" selected":"") + ">Full-Screen Multi-Line Text</option>";
  html += "<option value=2" + String(mode==2?" selected":"") + ">Lightshow: Rainbow Plasma</option>";
  html += "<option value=3" + String(mode==3?" selected":"") + ">Lightshow: Matrix Rain</option>";
  html += "<option value=4" + String(mode==4?" selected":"") + ">Lightshow: Warp Starfield</option>";
  html += "<option value=5" + String(mode==5?" selected":"") + ">Live Stream (DDP UDP :4048)</option>";
  html += "<option value=6" + String(mode==6?" selected":"") + ">Solid Color Fill</option>";
  html += "</select><br><br>";
  html += "Color: <input type=color name=col value=#00e6ff><br><br>";
  html += "Message:<br><textarea name=msg rows=3 cols=26>" + bannerText + "</textarea><br><br>";
  html += "Brightness (10-255): <input type=number name=bri min=10 max=255 value=" + String(brightness) + "><br><br>";
  html += "<input type=submit value=Apply></form></body></html>";
  server.send(200, "text/html", html);
}

void handleSet() {
  if (server.hasArg("mode")) mode = server.arg("mode").toInt();
  if (server.hasArg("msg")) bannerText = server.arg("msg");
  if (server.hasArg("col")) { uint16_t c = parseHexColor(server.arg("col")); textColor = c; solidColor = c; }
  if (server.hasArg("bri")) { brightness = constrain(server.arg("bri").toInt(), 10, 255); dma_display->setBrightness8(brightness); }
  if (mode == 7) redrawFullGrid(); else dma_display->fillScreen(0);
  server.sendHeader("Location", "/");
  server.send(303);
}

void processSerialCommand(String cmd) {
  cmd.trim();
  if (cmd.length() == 0) return;
  String upper = cmd; upper.toUpperCase();

  if (upper.startsWith("PAD ")) {
    int r = cmd.substring(4, 5).toInt();
    int c = cmd.substring(6, 7).toInt();
    uint16_t col = parseHexColor(cmd.substring(8));
    if (mode != 7) { mode = 7; redrawFullGrid(); }
    drawPad(r, c, col);
  } else if (upper.startsWith("GRID ")) {
    String hex = cmd.substring(5);
    if (mode != 7) { mode = 7; redrawFullGrid(); }
    for (int i = 0; i < 64 && (i * 6 + 6) <= hex.length(); i++) {
      uint16_t col = parseHexColor(hex.substring(i * 6, i * 6 + 6));
      drawPad(i / 8, i % 8, col);
    }
  } else if (upper.startsWith("CLEAR")) {
    resetIdleGrid();
    if (mode == 7) redrawFullGrid(); else dma_display->fillScreen(0);
  } else if (upper.startsWith("MODE ")) {
    mode = constrain(cmd.substring(5).toInt(), 0, 7);
    if (mode == 7) redrawFullGrid(); else dma_display->fillScreen(0);
  } else if (upper.startsWith("BRI ")) {
    brightness = constrain(cmd.substring(4).toInt(), 10, 255);
    dma_display->setBrightness8(brightness);
  } else if (upper.startsWith("COL ")) {
    uint16_t c = parseHexColor(cmd.substring(4));
    textColor = c; solidColor = c;
    if (mode != 0 && mode != 1) mode = 6;
  } else if (upper.startsWith("MSG ")) {
    bannerText = cmd.substring(4); bannerText.replace("\\n", "\n");
    if (mode != 0) mode = 1;
    dma_display->fillScreen(0);
  }
}

uint16_t wheel(uint8_t pos) {
  if (pos < 85) return dma_display->color565(pos * 3, 255 - pos * 3, 0);
  if (pos < 170) { pos -= 85; return dma_display->color565(255 - pos * 3, 0, pos * 3); }
  pos -= 170; return dma_display->color565(0, pos * 3, 255 - pos * 3);
}

void setup() {
  Serial.begin(115200);
  HUB75_I2S_CFG::i2s_pins _pins = {2, 6, 10, 3, 7, 11, 39, 38, 37, 36, 21, 33, 35, 34};
  HUB75_I2S_CFG mxconfig(128, 64, 1, _pins);
  dma_display = new MatrixPanel_I2S_DMA(mxconfig);
  dma_display->begin();
  dma_display->setBrightness8(brightness);
  resetIdleGrid();
  redrawFullGrid();
  for (int x = 0; x < 128; x++) drops[x] = random(0, 64);

  WiFi.mode(WIFI_AP);
  WiFi.softAP(ap_ssid, ap_pass);
  udp.begin(4048);
  server.on("/", handleRoot);
  server.on("/set", HTTP_POST, handleSet);
  server.begin();
}

void handleUdpPacket() {
  int pkt = udp.parsePacket();
  if (pkt <= 0) return;
  int len = udp.read(udpBuf, sizeof(udpBuf) - 1);
  if (len <= 0) return;
  udpBuf[len] = 0;
  if (udpBuf[0] >= 32) {
    String payload((char*)udpBuf);
    int start = 0;
    while (start < payload.length()) {
      int nl = payload.indexOf('\n', start);
      String line = (nl < 0) ? payload.substring(start) : payload.substring(start, nl);
      line.replace("\r", "");
      processSerialCommand(line);
      if (nl < 0) break;
      start = nl + 1;
    }
    return;
  }
  if (mode == 5 && len > 10) {
    uint32_t off = ((uint32_t)udpBuf[4] << 24) | ((uint32_t)udpBuf[5] << 16) | ((uint32_t)udpBuf[6] << 8) | udpBuf[7];
    int pxStart = off / 3;
    for (int i = 10, p = pxStart; i + 2 < len && p < 8192; i += 3, p++) {
      dma_display->drawPixelRGB888(p % 128, p / 128, udpBuf[i], udpBuf[i+1], udpBuf[i+2]);
    }
  }
}

void loop() {
  server.handleClient();
  while (Serial.available()) {
    String line = Serial.readStringUntil('\n');
    processSerialCommand(line);
  }
  handleUdpPacket();

  if (mode == 7 || mode == 5) return;


  static uint32_t lastDraw = 0;
  uint32_t interval = (mode >= 2 && mode <= 4) ? 30 : 200;
  if (millis() - lastDraw < interval) return;
  lastDraw = millis();

  if (mode == 2) {
    float t = millis() * 0.004;
    for (int y = 0; y < 64; y += 2)
      for (int x = 0; x < 128; x += 2)
        dma_display->fillRect(x, y, 2, 2, wheel((uint8_t)((sin(x * 0.07 + t) + sin(y * 0.1 + t) + sin((x + y) * 0.05 - t) + 3.0) * 42.0)));
  } else if (mode == 3) {
    for (int x = 0; x < 128; x += 2) {
      dma_display->drawPixel(x, (drops[x] + 54) % 64, 0);
      dma_display->drawPixel(x, drops[x], dma_display->color565(180, 255, 180));
      if (drops[x] > 0) dma_display->drawPixel(x, drops[x] - 1, dma_display->color565(0, 180, 40));
      drops[x] = (drops[x] + 1) % 64;
    }
  } else if (mode == 4) {
    dma_display->fillScreen(0);
    uint32_t t = millis() / 20;
    for (int i = 0; i < 70; i++) {
      int z = 64 - ((t + i * 9) % 63);
      int sx = 64 + (((i * 37 % 128) - 64) * 32) / z;
      int sy = 32 + (((i * 53 % 64) - 32) * 32) / z;
      if (sx >= 0 && sx < 128 && sy >= 0 && sy < 64)
        dma_display->drawPixel(sx, sy, wheel((i * 11 + t) & 255));
    }
  } else if (mode == 6) {
    dma_display->fillScreen(solidColor);
  } else if (mode == 0) {
    dma_display->fillScreen(0); dma_display->setTextWrap(true); dma_display->setTextSize(1);
    dma_display->setTextColor(dma_display->color565(0, 230, 255)); dma_display->setCursor(4, 4); dma_display->print("AP: 192.168.4.1");
    dma_display->drawFastHLine(2, 16, 124, dma_display->color565(50, 50, 70));
    dma_display->setTextColor(textColor); dma_display->setCursor(2, 22); dma_display->print(bannerText);
  } else {
    dma_display->fillScreen(0); dma_display->setTextWrap(true); dma_display->setTextSize(1);
    dma_display->setTextColor(textColor); dma_display->setCursor(2, 4); dma_display->print(bannerText);
  }
}
