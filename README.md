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
- **Marcha engranada** (la app aprende el desarrollo real de cada marcha) con aviso de subir marcha.
- **Consumo instantáneo** en L/100 km (o en L/h si estás parado), con color verde, ámbar o rojo y una barra
  que marca tu consumo medio.
- **Consumo medio con su margen de error, caudal (L/h), carga, potencia y par estimados.**
- **Depósito:** autonomía, litros que quedan y km desde el último lleno.
- **Precisión:** margen actual de los km y del gasoil, y qué hacer para bajarlo.
- **Todos los sensores** que ofrece la centralita, en una lista en directo.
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

## Cómo calcula (versión 3)

El motor de cálculo está en `engine/`, es Kotlin puro y se prueba contra un coche virtual.

**Velocidad y kilómetros** (`SpeedFusion.kt`)
- Un filtro de Kalman une la velocidad OBD (km/h enteros), las rpm con la marcha metida (mucho más finas) y,
  si se activa, el GPS. Cada lectura entra con su instante real.
- La escala de la velocidad (en el Toledo, ≈×1,10) se calibra sola con el GPS, o a mano con los km reales.
- Los cortes de conexión de hasta 2 min se rellenan; con GPS se miden. Las lecturas cortadas o absurdas se descartan.

**Consumo** (`FuelEngine.kt`)
- Usa la mejor fuente que dé el coche: caudal directo (PID 5E, 9D o A2), caudalímetro + sonda lambda, o carga del motor.
- La EDC15 del Toledo solo da la carga: litros = carga × inyección máxima, limitada por el aire que entra
  (presión, temperatura, llenado según rpm) y por el par del motor. La carga con inyección cero se aprende en retención.
- La calibración tiene un factor por zona de carga (suave, media, a fondo) y combina, según la fiabilidad de cada uno:
  1. el valor de fábrica (±15 %);
  2. el balance de energía: gasoil necesario según peso, aire, rodadura y desnivel (barómetro del móvil), ±10 %;
  3. cada lleno anotado, descontando los km hechos sin la app si se apuntan los del cuadro.

**Qué se pregunta** (`Pids.kt`): la línea K da unas 5 respuestas por segundo, así que siempre se pide lo más atrasado
respecto a lo que hace falta. En CAN se piden hasta 6 sensores por petición.

### Error en el banco de pruebas

Con el coche virtual (centralita, masa y rendimiento distintos de los que supone la app). Son simulaciones, **no medidas en carretera**:

| | 2.15 | 3.0 |
|---|---|---|
| Km en ciudad, escala corregida a mano | 1,6 % | 0,7 % |
| Km tras calibrar con GPS | – | < 0,5 % |
| Litros sin ningún repostaje (media de 16 coches) | 6,2 % | 4,1 % |
| Litros tras 1 lleno / 2 llenos | – | 1,6 % / 1,2 % |

Potencia y par son estimaciones a partir del consumo; para medirlos está Dyno OBD.

### Para que clave los números

1. Panel *Precisión* → **MEJORAR** → activa el **GPS** y conduce unos minutos por carretera.
2. Llena a tope y pulsa **HE REPOSTADO** (litros y km totales del cuadro). Repite en cada lleno.

En *Ajustes → Ver registro OBD* aparece la comunicación con el adaptador, por si algo no conecta.

## Compilar

```bash
./gradlew assembleRelease   # APK en app/build/outputs/apk/release/
./gradlew testDebugUnitTest # tests del motor de cálculo y de la comunicación OBD
```

GitHub Actions compila el APK en cada push (workflow *Compilar APK*).
La APK se firma con `app/toledo-release.jks`. Es una clave de uso personal y conviene conservarla, porque
permite instalar versiones nuevas encima de la anterior sin desinstalar.

Fuentes Orbitron y Rajdhani con licencia SIL Open Font License (`FONTS_LICENSE_OFL.txt`).
