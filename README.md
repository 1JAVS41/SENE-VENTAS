# SENE.VENTAS - Android nativo
Aplicación Android nativa en Kotlin. Guarda productos, ventas, movimientos y turno localmente.
## Compilar
El flujo de GitHub Actions **Compilar APK SENE VENTAS** se ejecuta al subir cambios a `main` y a las ramas de reconstrucción. También permite ejecución manual desde la pestaña Actions. Descarga el artefacto **SENE-VENTAS** desde la ejecución completada.
## Datos
Las ventas y el inventario funcionan sin internet. La hora de internet y WhatsApp requieren conexión. El PIN de patrón se crea en el teléfono la primera vez que se entra a SOY PATRÓN.

## Versión y entrega
La versión empezó en 3.0.0 y sube de 1 en 1 con contador propio de VENTAS (esta entrega: 3.0.9, código 30009; la página de descarga ya publica 3.0.8). La versión instalada se ve en la pantalla inicial y en el encabezado de las pantallas. La APK de entrega se compila en release, sin depuración, firmada con la llave permanente ya configurada en el flujo de compilación.
