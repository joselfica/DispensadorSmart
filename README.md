# 🐾 Dispensador Smart

Dispensador inteligente de alimento para mascotas. Una aplicación Android permite controlarlo por Wi-Fi: un ESP32 acciona la compuerta, mide el nivel del depósito y se comunica con la app mediante Firebase.

## Funcionalidades
* Inicio de sesión con roles (administrador y usuario), bloqueo al tercer intento fallido y auditoría.
* Dispensado manual de 30, 50 o 100 g, con confirmación del dispositivo.
* Consulta del nivel de alimento mediante un sensor ultrasónico.
* Horarios programados que el ESP32 ejecuta con su propio reloj, incluso sin Internet.
* Historial de dispensados y almacenamiento temporal cuando no hay conexión.
* Panel de administrador para habilitar el equipo, desbloquear cuentas y revisar la actividad.
* Comunicación sobre HTTPS/TLS con mensajes firmados (HMAC-SHA256).

## Tecnologías
* **App:** Android (Kotlin + XML) y SQLite.
* **Nube:** Firebase Authentication, Realtime Database y Firestore.
* **Hardware:** ESP32 DevKit V1, sensor HC-SR04, servo SG90 y reloj RTC DS1302.

## Cuentas de prueba

| Rol | Correo | Contraseña |
| :--- | :--- | :--- |
| Administrador | `admin@test.com` | `123456` |
| Usuario | `usuario@test.com` | `123456` |
