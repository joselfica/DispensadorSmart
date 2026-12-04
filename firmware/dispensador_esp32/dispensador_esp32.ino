/*
  Dispensador Smart - Firmware ESP32 (Evaluacion 3)
  ESP32 DevKit V1 + HC-SR04 + servo SG90 + RTC MH (DS1302) + Firebase Realtime Database

  Bibliotecas (Gestor de bibliotecas de Arduino IDE):
    - ArduinoJson (Benoit Blanchon), version 7
    - ESP32Servo
    - Rtc by Makuna
  WiFi, HTTPClient, WiFiClientSecure, Preferences y mbedtls vienen con el paquete "esp32".

  Monitor serie: 115200 baudios, fin de linea "Nueva linea".
  Comandos locales por USB: S = estado, D30 / D50 / D100 = dispensar.
*/
#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <HTTPClient.h>
#include <Preferences.h>
#include <ArduinoJson.h>
#include <ESP32Servo.h>
#include <ThreeWire.h>
#include <RtcDS1302.h>
#include <mbedtls/md.h>
#include <esp_sntp.h>
#include <sys/time.h>
#include <time.h>

#include "secretos.h"
#include "certificados.h"

// ---------------- Pines ----------------
const int PIN_SERVO = 13;
const int PIN_TRIG = 26;
const int PIN_ECHO = 27;   // SIEMPRE a traves del divisor 1k / 2k
const int PIN_RTC_CLK = 32;
const int PIN_RTC_DAT = 33;
const int PIN_RTC_RST = 25;

// ---------------- Ajustes ----------------
const int ANGULO_CERRADO = 0;
const int ANGULO_ABIERTO = 90;
const float LIMITE_VACIO_CM = 22.0;
const char* ZONA_HORARIA = "<-04>4<-03>,M9.1.6/24,M4.1.6/24";  // America/Santiago

const unsigned long CADA_COMANDO_MS = 2000;
const unsigned long CADA_HORARIOS_MS = 30000;
const unsigned long CADA_TELEMETRIA_MS = 20000;
const long VIGENCIA_ORDEN_S = 120;   // una orden mas antigua se rechaza
const int VENTANA_HORARIO_MIN = 3;   // margen para ejecutar un horario
const int MAX_PENDIENTES = 30;       // eventos guardados sin conexion
const int MAX_HORARIOS = 10;
const time_t HORA_MINIMA = 1750000000;  // antes de esto, el reloj no es confiable

// ---------------- Objetos ----------------
ThreeWire cableRtc(PIN_RTC_DAT, PIN_RTC_CLK, PIN_RTC_RST);
RtcDS1302<ThreeWire> rtc(cableRtc);
Servo compuerta;
Preferences memoria;
WiFiClientSecure clienteDb;
HTTPClient httpDb;

// ---------------- Estado ----------------
String idToken;
unsigned long tokenObtenidoEn = 0;
String ultimaOrden;
String horariosJson;
String ejecutadosJson;
bool habilitado = true;
unsigned long ciclos = 0;
volatile bool horaNtpRecibida = false;

unsigned long proximoWifi = 10000;
unsigned long esperaWifi = 10000;
unsigned long proximaRed = 0;
unsigned long esperaRed = 2000;
unsigned long ultimoComando = 0;
unsigned long ultimoHorarios = 0;
unsigned long ultimaTelemetria = 0;
unsigned long ultimaRevisionHora = 0;
bool pedirHorarios = true;
bool pedirTelemetria = true;
bool wifiAntes = false;

bool toca(unsigned long instante) { return (long)(millis() - instante) >= 0; }
bool horaValida() { return time(nullptr) > HORA_MINIMA; }

// =====================================================================
//  Integridad: firma HMAC-SHA256 y validacion de entradas
// =====================================================================
String firmar(const String& texto) {
  uint8_t salida[32];
  mbedtls_md_hmac(mbedtls_md_info_from_type(MBEDTLS_MD_SHA256),
                  (const unsigned char*)CLAVE_FIRMA, strlen(CLAVE_FIRMA),
                  (const unsigned char*)texto.c_str(), texto.length(), salida);
  char hex[65];
  for (int i = 0; i < 32; i++) snprintf(hex + i * 2, 3, "%02x", salida[i]);
  return String(hex);
}

// Comparacion en tiempo constante
bool firmaCorrecta(const String& texto, const char* firma) {
  String esperada = firmar(texto);
  if (strlen(firma) != esperada.length()) return false;
  uint8_t diferencia = 0;
  for (unsigned int i = 0; i < esperada.length(); i++) diferencia |= esperada[i] ^ firma[i];
  return diferencia == 0;
}

// Los identificadores forman parte de rutas: solo letras, numeros y guion
bool idValido(const char* id) {
  size_t n = strlen(id);
  if (n < 1 || n > 64) return false;
  for (size_t i = 0; i < n; i++)
    if (!isalnum((unsigned char)id[i]) && id[i] != '-') return false;
  return true;
}

bool porcionValida(int g) { return g == 30 || g == 50 || g == 100; }

int minutosDeHora(const char* h) {  // "HH:MM" -> minutos, -1 si es invalida
  if (strlen(h) != 5 || h[2] != ':') return -1;
  if (!isdigit((unsigned char)h[0]) || !isdigit((unsigned char)h[1]) ||
      !isdigit((unsigned char)h[3]) || !isdigit((unsigned char)h[4])) return -1;
  int hh = (h[0] - '0') * 10 + (h[1] - '0');
  int mm = (h[3] - '0') * 10 + (h[4] - '0');
  if (hh > 23 || mm > 59) return -1;
  return hh * 60 + mm;
}

// =====================================================================
//  Sensor y actuador
// =====================================================================
float unaLectura() {
  digitalWrite(PIN_TRIG, LOW);
  delayMicroseconds(2);
  digitalWrite(PIN_TRIG, HIGH);
  delayMicroseconds(10);
  digitalWrite(PIN_TRIG, LOW);
  unsigned long duracion = pulseIn(PIN_ECHO, HIGH, 30000UL);
  float cm = duracion * 0.0343 / 2.0;
  if (duracion == 0 || cm < 2.0 || cm > 400.0) return -1;
  return cm;
}

// Mediana de 3 lecturas; exige al menos 2 validas
float medirDistanciaCm() {
  float v[3];
  int n = 0;
  for (int i = 0; i < 3; i++) {
    float cm = unaLectura();
    if (cm > 0) v[n++] = cm;
    delay(60);
  }
  if (n < 2) return -1;
  if (n == 2) return (v[0] + v[1]) / 2.0;
  return max(min(v[0], v[1]), min(max(v[0], v[1]), v[2]));
}

const char* estadoDeposito(float cm) {
  if (!habilitado) return "DESHABILITADO";
  if (cm < 0) return "SIN_LECTURA";
  if (cm > LIMITE_VACIO_CM) return "VACIO";
  return "LISTO";
}

// El servo solo se energiza mientras se mueve (ahorro de energia)
void moverCompuerta(int tiempoAbiertaMs) {
  compuerta.attach(PIN_SERVO, 500, 2400);
  compuerta.write(ANGULO_ABIERTO);
  delay(tiempoAbiertaMs);
  compuerta.write(ANGULO_CERRADO);
  delay(500);
  compuerta.detach();
}

int tiempoPorcion(int gramos) {  // Calibrar con el alimento real
  if (gramos == 30) return 600;
  if (gramos == 100) return 2000;
  return 1000;
}

// =====================================================================
//  Cola persistente de eventos (sobrevive a cortes de luz y de red)
// =====================================================================
String claveCola(int posicion) { return "e" + String(posicion % MAX_PENDIENTES); }
int pendientes() { return memoria.getInt("q_n", 0); }

void quitarPrimero() {
  int n = pendientes();
  if (n == 0) return;
  int inicio = memoria.getInt("q_ini", 0);
  memoria.remove(claveCola(inicio).c_str());
  memoria.putInt("q_ini", (inicio + 1) % MAX_PENDIENTES);
  memoria.putInt("q_n", n - 1);
}

void encolar(const String& evento) {
  if (pendientes() >= MAX_PENDIENTES) {
    Serial.println("E,COLA_LLENA,se descarta el mas antiguo");
    quitarPrimero();
  }
  int n = pendientes();
  int inicio = memoria.getInt("q_ini", 0);
  memoria.putString(claveCola(inicio + n).c_str(), evento);
  memoria.putInt("q_n", n + 1);
}

String primerPendiente() {
  return memoria.getString(claveCola(memoria.getInt("q_ini", 0)).c_str(), "");
}

void registrarEvento(const String& id, int gramos, const char* origen,
                     const char* resultado, const String& uid, float cm) {
  long ts = horaValida() ? (long)time(nullptr) : 0;
  long mm = cm < 0 ? -1 : lroundf(cm * 10);
  String base = "EVT|" + id + "|" + String(gramos) + "|" + origen + "|" + resultado +
                "|" + String(ts) + "|" + uid + "|" + String(mm);
  JsonDocument doc;
  doc["id"] = id;
  doc["gramos"] = gramos;
  doc["origen"] = origen;
  doc["resultado"] = resultado;
  doc["ts"] = ts;
  doc["uid"] = uid;
  doc["distancia_mm"] = mm;
  doc["firma"] = firmar(base);
  String json;
  serializeJson(doc, json);
  encolar(json);
}

// Punto unico de dispensado: app, horario y USB pasan por las mismas reglas
const char* dispensar(const String& id, int gramos, const char* origen, const String& uid) {
  float cm = medirDistanciaCm();
  const char* resultado = "OK";
  if (!habilitado && strcmp(origen, "USB") != 0) resultado = "DESHABILITADO";
  else if (cm < 0) resultado = "SIN_LECTURA";
  else if (cm > LIMITE_VACIO_CM) resultado = "VACIO";
  else {
    moverCompuerta(tiempoPorcion(gramos));
    memoria.putULong("ciclos", ++ciclos);
  }
  Serial.printf("E,DISPENSAR,%s,%d,%s\n", origen, gramos, resultado);
  registrarEvento(id, gramos, origen, resultado, uid, cm);
  pedirTelemetria = true;
  return resultado;
}

// =====================================================================
//  Reloj: RTC DS1302 (sin Internet) + NTP (corrige el RTC)
// =====================================================================
void alSincronizarNtp(struct timeval*) { horaNtpRecibida = true; }

void iniciarReloj() {
  setenv("TZ", ZONA_HORARIA, 1);
  tzset();
  rtc.Begin();
  if (rtc.GetIsWriteProtected()) rtc.SetIsWriteProtected(false);
  if (!rtc.GetIsRunning()) rtc.SetIsRunning(true);
  if (rtc.IsDateTimeValid()) {
    time_t t = rtc.GetDateTime().Unix32Time();  // el RTC guarda UTC
    if (t > HORA_MINIMA) {
      struct timeval tv = { t, 0 };
      settimeofday(&tv, nullptr);
      Serial.println("E,RELOJ,hora tomada del RTC");
      return;
    }
  }
  Serial.println("E,RELOJ,RTC sin hora; se espera NTP");
}

void actualizarRtcDesdeNtp() {
  if (!horaNtpRecibida) return;
  horaNtpRecibida = false;
  RtcDateTime ahora;
  ahora.InitWithUnix32Time((uint32_t)time(nullptr));
  rtc.SetDateTime(ahora);
  Serial.println("E,RELOJ,RTC ajustado con NTP");
}

// =====================================================================
//  Horarios (se ejecutan en el ESP32, con o sin Internet)
// =====================================================================
void revisarHorarios() {
  if (!horaValida() || horariosJson.length() == 0) return;
  time_t t = time(nullptr);
  struct tm local;
  localtime_r(&t, &local);
  int ahoraMin = local.tm_hour * 60 + local.tm_min;
  long hoy = (local.tm_year + 1900) * 10000L + (local.tm_mon + 1) * 100 + local.tm_mday;
  int bitDia = (local.tm_wday + 6) % 7;  // 0 = lunes ... 6 = domingo

  JsonDocument horarios, ejecutados;
  if (deserializeJson(horarios, horariosJson)) return;
  deserializeJson(ejecutados, ejecutadosJson);

  for (JsonPair par : horarios.as<JsonObject>()) {
    JsonObject h = par.value().as<JsonObject>();
    if (!(h["activo"] | false)) continue;
    if (!((h["dias"] | 0) & (1 << bitDia))) continue;
    const char* hora = h["hora"] | "";
    int atraso = ahoraMin - minutosDeHora(hora);
    if (minutosDeHora(hora) < 0 || atraso < 0 || atraso >= VENTANA_HORARIO_MIN) continue;
    String clave = String(par.key().c_str()) + "@" + hora;
    if ((ejecutados[clave] | 0L) == hoy) continue;

    // Marcar ANTES de mover: un reinicio no repite la racion
    ejecutados[clave] = hoy;
    ejecutadosJson = "";
    serializeJson(ejecutados, ejecutadosJson);
    memoria.putString("ejec", ejecutadosJson);

    String id = "h" + String(hoy) + "-" + String(minutosDeHora(hora)) + "-" +
                String(par.key().c_str()).substring(0, 12);
    dispensar(id, h["gramos"] | 50, "HORARIO", "-");
  }
}

// =====================================================================
//  Red: HTTPS con certificado verificado
// =====================================================================
void falloDeRed() {
  httpDb.end();
  clienteDb.stop();
  proximaRed = millis() + esperaRed;
  Serial.printf("E,RED,reintento en %lu s\n", esperaRed / 1000);
  esperaRed = min(esperaRed * 2, 60000UL);
}

bool iniciarSesion() {
  httpDb.end();
  clienteDb.stop();  // libera memoria antes de abrir otra conexion TLS
  WiFiClientSecure cliente;
  cliente.setCACert(CERTIFICADOS_RAIZ);
  HTTPClient http;
  String url = String("https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=") + API_KEY;
  if (!http.begin(cliente, url)) return false;
  http.addHeader("Content-Type", "application/json");
  JsonDocument pedido;
  pedido["email"] = DEVICE_EMAIL;
  pedido["password"] = DEVICE_PASSWORD;
  pedido["returnSecureToken"] = true;
  String cuerpo;
  serializeJson(pedido, cuerpo);
  int codigo = http.POST(cuerpo);
  bool ok = false;
  if (codigo == 200) {
    JsonDocument respuesta;
    if (!deserializeJson(respuesta, http.getString())) {
      idToken = respuesta["idToken"] | "";
      ok = idToken.length() > 0;
      tokenObtenidoEn = millis();
    }
  }
  http.end();
  Serial.printf("E,SESION,%s (HTTP %d)\n", ok ? "OK" : "FALLO", codigo);
  return ok;
}

// Devuelve el codigo HTTP. La URL no se imprime porque contiene el token.
int peticion(const char* metodo, const String& ruta, const String& cuerpo, String* respuesta = nullptr) {
  String url = String(DATABASE_URL) + "/" + ruta + ".json?auth=" + idToken;
  if (!httpDb.begin(clienteDb, url)) { falloDeRed(); return -1; }
  httpDb.addHeader("Content-Type", "application/json");
  int codigo = httpDb.sendRequest(metodo, cuerpo);
  if (codigo == 200) {
    String texto = httpDb.getString();
    if (respuesta) *respuesta = texto;
    httpDb.end();
    esperaRed = 2000;
    return codigo;
  }
  Serial.printf("E,HTTP,%s %s -> %d\n", metodo, ruta.c_str(), codigo);
  if (codigo == 401) idToken = "";
  falloDeRed();
  return codigo;
}

void publicarTelemetria() {
  float cm = medirDistanciaCm();
  JsonDocument doc;
  doc["distancia_cm"] = cm < 0 ? -1.0 : roundf(cm * 10) / 10.0;
  doc["estado"] = estadoDeposito(cm);
  doc["ciclos"] = ciclos;
  doc["pendientes"] = pendientes();
  doc["rtc_ok"] = rtc.IsDateTimeValid();
  doc["ts"][".sv"] = "timestamp";
  String json;
  serializeJson(doc, json);
  if (peticion("PUT", "dispensador/telemetria", json) == 200) {
    Serial.printf("TX,WIFI,TEL,%.1f,%s\n", cm, estadoDeposito(cm));
    pedirTelemetria = false;
    ultimaTelemetria = millis();
  }
}

void responderOrden(const String& id, const char* resultado) {
  JsonDocument doc;
  doc["id"] = id;
  doc["resultado"] = resultado;
  doc["ts"][".sv"] = "timestamp";
  String json;
  serializeJson(doc, json);
  if (peticion("PUT", "dispensador/respuesta", json) == 200)
    Serial.printf("TX,WIFI,RESP,%s,%s\n", id.c_str(), resultado);
}

void revisarOrden() {
  String texto;
  if (peticion("GET", "dispensador/comando", "", &texto) != 200 || texto == "null") return;
  JsonDocument doc;
  if (deserializeJson(doc, texto)) return;

  const char* id = doc["id"] | "";
  const char* tipo = doc["tipo"] | "";
  const char* uid = doc["uid"] | "";
  const char* firma = doc["firma"] | "";
  int gramos = doc["gramos"] | -1;
  long ts = doc["ts"] | 0L;

  if (!idValido(id) || ultimaOrden == id) return;
  Serial.printf("RX,WIFI,CMD,%s,%s,%d\n", id, tipo, gramos);

  // Se recuerda antes de actuar: nunca se ejecuta dos veces la misma orden
  ultimaOrden = id;
  memoria.putString("orden", ultimaOrden);

  String base = "CMD|" + String(id) + "|" + tipo + "|" + String(gramos) + "|" + String(ts) + "|" + uid;
  long edad = (long)time(nullptr) - ts;
  const char* resultado;
  if (!idValido(uid) || !firmaCorrecta(base, firma)) resultado = "FIRMA_INVALIDA";
  else if (edad > VIGENCIA_ORDEN_S || edad < -VIGENCIA_ORDEN_S) resultado = "EXPIRADA";
  else if (strcmp(tipo, "ESTADO") == 0) { resultado = "OK"; pedirTelemetria = true; }
  else if (strcmp(tipo, "DISPENSAR") == 0 && porcionValida(gramos)) resultado = dispensar(id, gramos, "APP", uid);
  else resultado = "ORDEN_INVALIDA";

  responderOrden(id, resultado);
}

// Descarga horarios y configuracion, valida cada uno y los guarda en flash
void sincronizarHorarios() {
  String texto;
  if (peticion("GET", "dispensador/horarios", "", &texto) != 200) return;
  JsonDocument recibidos, validos;
  if (deserializeJson(recibidos, texto)) return;
  validos.to<JsonObject>();
  int n = 0;
  for (JsonPair par : recibidos.as<JsonObject>()) {
    const char* id = par.key().c_str();
    JsonObject h = par.value().as<JsonObject>();
    const char* hora = h["hora"] | "";
    const char* firma = h["firma"] | "";
    int dias = h["dias"] | 0;
    int gramos = h["gramos"] | 0;
    bool activo = h["activo"] | false;
    String base = "HOR|" + String(id) + "|" + hora + "|" + String(dias) + "|" +
                  String(gramos) + "|" + String(activo ? 1 : 0);
    if (!idValido(id) || minutosDeHora(hora) < 0 || dias < 1 || dias > 127 ||
        !porcionValida(gramos) || !firmaCorrecta(base, firma)) {
      Serial.printf("E,HORARIO_RECHAZADO,%s\n", id);
      continue;
    }
    if (n++ >= MAX_HORARIOS) break;
    JsonObject v = validos[id].to<JsonObject>();
    v["hora"] = hora;
    v["dias"] = dias;
    v["gramos"] = gramos;
    v["activo"] = activo;
  }
  String nuevo;
  serializeJson(validos, nuevo);
  if (nuevo != horariosJson) {  // escribir solo si cambia: cuida la flash
    horariosJson = nuevo;
    memoria.putString("hor", horariosJson);
    Serial.println("RX,WIFI,HORARIOS," + horariosJson);
  }

  if (peticion("GET", "dispensador/config/habilitado", "", &texto) != 200) return;
  bool nuevoHabilitado = texto != "false";
  if (nuevoHabilitado != habilitado) {
    habilitado = nuevoHabilitado;
    memoria.putBool("hab", habilitado);
    pedirTelemetria = true;
  }
  pedirHorarios = false;
  ultimoHorarios = millis();
}

// Envia el evento pendiente mas antiguo. Solo se borra si Firebase confirma.
void enviarPendiente() {
  if (pendientes() == 0) return;
  String evento = primerPendiente();
  JsonDocument doc;
  if (evento.length() == 0 || deserializeJson(doc, evento)) { quitarPrimero(); return; }
  String id = doc["id"] | "";
  int codigo = peticion("PUT", "dispensador/eventos/" + id, evento);
  if (codigo == 200) {
    quitarPrimero();
    Serial.printf("TX,WIFI,EVT,%s (quedan %d)\n", id.c_str(), pendientes());
  } else if (codigo == 400) {
    quitarPrimero();  // dato rechazado: no debe bloquear la cola
  }
}

// =====================================================================
//  Reconexion automatica y comandos locales
// =====================================================================
void mantenerWifi() {
  if (WiFi.status() == WL_CONNECTED) {
    if (!wifiAntes) {
      wifiAntes = true;
      esperaWifi = 10000;
      esperaRed = 2000;
      proximaRed = millis();
      pedirHorarios = pedirTelemetria = true;
      Serial.println("E,WIFI,CONECTADO," + WiFi.localIP().toString());
    }
    return;
  }
  if (wifiAntes) {
    wifiAntes = false;
    httpDb.end();
    clienteDb.stop();
    proximoWifi = millis() + esperaWifi;
    Serial.println("E,WIFI,PERDIDO: se mantienen horarios con el RTC");
  }
  if (toca(proximoWifi)) {
    Serial.println("E,WIFI,reintentando");
    WiFi.disconnect();
    WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
    esperaWifi = min(esperaWifi * 2, 60000UL);
    proximoWifi = millis() + esperaWifi;
  }
}

void atenderSerial() {
  if (!Serial.available()) return;
  String linea = Serial.readStringUntil('\n');
  linea.trim();
  linea.toUpperCase();
  if (linea.length() == 0) return;
  Serial.println("RX,USB," + linea);
  if (linea == "S") {
    float cm = medirDistanciaCm();
    Serial.printf("T,%.1f,%s,%lu,pendientes=%d\n", cm, estadoDeposito(cm), ciclos, pendientes());
  } else if (linea.startsWith("D")) {
    int gramos = linea.length() == 1 ? 50 : linea.substring(1).toInt();
    if (porcionValida(gramos))
      dispensar("u" + String((long)time(nullptr)) + "-" + String(millis()), gramos, "USB", "-");
    else Serial.println("E,PORCION_INVALIDA");
  } else {
    Serial.println("E,COMANDO_DESCONOCIDO");
  }
}

// =====================================================================
void setup() {
  Serial.begin(115200);
  Serial.setTimeout(50);
  setCpuFrequencyMhz(80);  // suficiente para Wi-Fi y consume menos

  pinMode(PIN_TRIG, OUTPUT);
  pinMode(PIN_ECHO, INPUT);
  digitalWrite(PIN_TRIG, LOW);
  compuerta.setPeriodHertz(50);
  compuerta.attach(PIN_SERVO, 500, 2400);
  compuerta.write(ANGULO_CERRADO);
  delay(500);
  compuerta.detach();

  memoria.begin("disp", false);
  ultimaOrden = memoria.getString("orden", "");
  horariosJson = memoria.getString("hor", "");
  ejecutadosJson = memoria.getString("ejec", "{}");
  habilitado = memoria.getBool("hab", true);
  ciclos = memoria.getULong("ciclos", 0);

  iniciarReloj();

  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(true);
  WiFi.setSleep(true);  // modem sleep entre transmisiones
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
  sntp_set_time_sync_notification_cb(alSincronizarNtp);
  configTzTime(ZONA_HORARIA, "pool.ntp.org", "time.google.com");

  clienteDb.setCACert(CERTIFICADOS_RAIZ);
  httpDb.setReuse(true);
  httpDb.setConnectTimeout(5000);
  httpDb.setTimeout(5000);

  Serial.println("E,INICIO,Dispensador Smart listo");
}

void loop() {
  atenderSerial();
  mantenerWifi();
  actualizarRtcDesdeNtp();

  if (millis() - ultimaRevisionHora >= 1000) {
    ultimaRevisionHora = millis();
    revisarHorarios();
  }

  // Sin hora valida no se puede verificar el certificado ni la vigencia de ordenes
  if (WiFi.status() == WL_CONNECTED && horaValida() && toca(proximaRed)) {
    if (idToken.length() == 0 || millis() - tokenObtenidoEn > 55UL * 60UL * 1000UL) {
      if (!iniciarSesion()) falloDeRed();
    } else if (pedirHorarios || millis() - ultimoHorarios >= CADA_HORARIOS_MS) {
      sincronizarHorarios();
    } else if (millis() - ultimoComando >= CADA_COMANDO_MS) {
      ultimoComando = millis();
      revisarOrden();
    } else if (pendientes() > 0) {
      enviarPendiente();
    } else if (pedirTelemetria || millis() - ultimaTelemetria >= CADA_TELEMETRIA_MS) {
      publicarTelemetria();
    }
  }
  delay(20);
}
