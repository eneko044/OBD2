# Toledo OBD

Panel de instrumentos para Android que lee un adaptador **OBD2 Bluetooth (ELM327)** y muestra en tiempo real
los datos de un **SEAT Toledo II 1.9 TDI (2003)**, incluido el consumo en **L/100 km**, que el coche no trae de serie.

**APK lista para instalar:** [`release/ToledoOBD.apk`](release/ToledoOBD.apk) (Android 8.0 o superior).

| Vertical | Horizontal |
|---|---|
| <img src="docs/portrait.png" width="300"> | <img src="docs/landscape.png" width="520"> |

## Qué muestra

- **Cuentarrevoluciones y velocímetro** analógicos con agujas rojas y arco luminoso. Al abrir la app y al
  conectar, las agujas hacen el barrido de arranque, como en un cuadro real. En zona roja (4500 rpm o más)
  el arco parpadea.
- **Marcha engranada** (estimada a partir de rpm y velocidad, caja 02J de 5 marchas) con aviso de subir marcha.
- **Consumo instantáneo** en L/100 km (o en L/h si estás parado), con color verde, ámbar o rojo y una barra
  que marca tu consumo medio.
- **Consumo medio, caudal (L/h) y carga del motor.**
- Relojes pequeños: **temperatura del motor, presión del turbo, temperatura de admisión y batería**, con
  avisos de motor frío, sobretemperatura o tensión baja.
- **Trayecto:** distancia, litros gastados, coste en €, tiempo, velocidad media y velocidad máxima. Se guarda
  al cerrar la app y se reinicia a mano.
- **Gráfica** del consumo de los últimos 2 minutos.
- **Lectura y borrado de códigos de avería** OBD genéricos, con su descripción.
- **Modo demo** para ver el panel sin estar en el coche.

## Cómo usarla

1. Empareja el adaptador en *Ajustes de Android → Bluetooth* (PIN habitual: `1234` o `0000`).
2. Pon el contacto o arranca el motor, abre la app y pulsa **CONECTAR OBD**.
3. La primera conexión puede tardar 10-20 s, porque el Toledo usa línea K (ISO 9141 / KWP2000), que es lenta
   al iniciarse. Después, la app se reconecta sola al último adaptador usado.

## Sobre el cálculo del consumo

La centralita EDC15 del TDI no envía el caudal de combustible por OBD, así que la app lo **estima** a partir de
la carga del motor (PID 04) y las rpm: cantidad inyectada ≈ carga × inyección máxima del motor elegido en
Ajustes (90, 110, 110 Stage 1, 130 o 150 CV). Si la centralita envía el PID 5E (caudal real), la app lo usa directamente.

Para afinar la cifra, en **Ajustes → Calibración**:

1. Llena el depósito y reinicia el trayecto.
2. Conduce con normalidad.
3. Al volver a llenar, escribe los litros repostados y pulsa **AJUSTAR**.

En *Ajustes → Ver registro OBD* aparece la comunicación con el adaptador, por si algo no conecta.

## Compilar

```bash
./gradlew assembleRelease   # APK en app/build/outputs/apk/release/
./gradlew testDebugUnitTest # tests del parser OBD y del modelo de consumo
```

GitHub Actions compila el APK en cada push (workflow *Compilar APK*).
La APK se firma con `app/toledo-release.jks`. Es una clave de uso personal y conviene conservarla, porque
permite instalar versiones nuevas encima de la anterior sin desinstalar.

Fuentes Orbitron y Rajdhani con licencia SIL Open Font License (`FONTS_LICENSE_OFL.txt`).

---

# Dyno OBD

Segunda app del repositorio (módulo `dyno`): un **banco de potencia** con el mismo adaptador ELM327.
Mide la aceleración del coche en una marcha a fondo y, con la masa, calcula potencia y par como un banco
de inercia. Vale para cualquier coche con OBD2 (gasolina o diésel, CAN o línea K).

**APK:** se compila en cada push en GitHub Actions (workflow *Compilar APK* → artefacto **DynoOBD-apk**, un .zip con la APK dentro). Android 8.0 o superior; se instala al lado de Toledo OBD sin sustituirla.

## Cómo mide

1. **Calibración de velocidad**: a velocidad constante en la marcha de los tirones, el GPS da la velocidad
   real a cada rpm (la potencia depende de ella al cuadrado, por eso no se fía solo de la del OBD).
2. **Deceleración en punto muerto** (ida y vuelta): mide la resistencia del aire y la rodadura
   (`F = f0 + f2·v²`, de ahí salen el Cx·S y el coeficiente de rodadura).
3. **Tirones a fondo** (lo ideal, 4: dos en cada sentido para anular pendiente y viento). Durante el tirón se
   leen las rpm lo más rápido posible (en CAN, rpm y velocidad en la misma petición, cabecera directa al
   motor, sin esperas del ELM). Las rpm se suavizan con regresión polinómica local y:
   `P_rueda = (m + inercia ruedas)·a·v + F(v)·v` y `P_motor = P_rueda / η + J_motor·ω·dω/dt`.
4. **Tirón de diagnóstico** (opcional): todos los sensores (turbo, temperaturas, mezcla, avance, MAF…).

El resultado sale corregido a **DIN 70020** (y SAE J1349 o ISO 1585 según combustible), con curva de
potencia y par, potencia en rueda, **margen de error desglosado**, diagnóstico y avisos. Si hay tirones en dos
marchas distintas, la inercia del motor se mide en vez de estimarse.

Todo lo grabado (OBD, GPS, acelerómetro, barómetro) se exporta en un `.json` junto al informe en texto, para
poder rehacer el cálculo. El núcleo de cálculo (`dynocore`) es Kotlin puro y se prueba contra un coche simulado
con curva de par conocida, que contesta como un ELM327 (CAN o línea K): `./gradlew :dynocore:test`.
La app también tiene un **modo demo** con ese simulador.

Seguridad: los tirones, en circuito o vía cerrada, o en un tramo recto sin tráfico **sin pasar los límites**.
La app avisa por voz al llegar a las rpm de corte y si se pasa la velocidad máxima que se le indique.
