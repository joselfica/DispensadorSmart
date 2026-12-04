# 🐾 Dispensador Smart

App Android (Kotlin + XML) y firmware ESP32 para un dispensador de alimento de mascotas controlado por Wi-Fi mediante Firebase.

## Componentes
ESP32 DevKit V1 · HC-SR04 (con divisor 1 kΩ / 2 kΩ en ECHO) · Servo SG90 · RTC MH (DS1302)

| ESP32 | Conexión |
| :--- | :--- |
| VIN (5 V) | VCC HC-SR04 y servo |
| 3V3 | VCC RTC |
| GND | GND común |
| GPIO 13 | Señal servo |
| GPIO 26 | TRIG |
| GPIO 27 | ECHO a través del divisor |
| GPIO 32 / 33 / 25 | RTC CLK / DAT / RST |

## Puesta en marcha

### 1. Firebase
1. En Authentication crea un usuario **exclusivo para el dispositivo**.
2. En Realtime Database crea el nodo `roles` (usa el UID de Authentication):
   ```json
   {
     "UID_ADMIN":       { "rol": "admin",       "alias": "Admin" },
     "UID_USUARIO":     { "rol": "usuario",     "alias": "Usuario" },
     "UID_DISPOSITIVO": { "rol": "dispositivo" }
   }
   ```
3. Publica `firebase/database.rules.json` en Realtime Database → Reglas.

### 2. ESP32
1. Instala en Arduino IDE el paquete **esp32** y las bibliotecas **ArduinoJson 7**, **ESP32Servo** y **Rtc by Makuna**.
2. En `firmware/dispensador_esp32/` copia `secretos.ejemplo.h` como `secretos.h` y complétalo.
3. Placa "ESP32 Dev Module", Verify, Upload. Monitor serie a 115200 con "Nueva línea".

### 3. App
Agrega en `local.properties` la misma clave del dispositivo (32 caracteres o más, sin comillas):
```
CLAVE_FIRMA=tu_clave_larga_y_aleatoria
```

## Funcionalidades
* Inicio de sesión, bloqueo al 3er intento, roles y auditoría.
* Dispensado manual con confirmación del dispositivo y consulta del sensor.
* Horarios ejecutados por el ESP32 con su reloj, aun sin Internet.
* Reconexión automática y almacenamiento temporal en el teléfono (SQLite) y en el ESP32 (flash).
* Mensajes firmados con HMAC-SHA256 sobre HTTPS/TLS.

Los horarios guardados con la versión anterior (Firestore) deben crearse de nuevo.
Las cuentas de prueba se entregan por privado: no se publican contraseñas en el repositorio.
