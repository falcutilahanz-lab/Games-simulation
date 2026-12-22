# Laser Tag AR (Java, CameraX, Canvas)

Landscape AR laser-tag MVP for low-end (3-4 GB RAM) Android phones. minSdk 24, targetSdk 34.

## Build
* **CI:** push to GitHub -> Actions -> *Build Debug APK* -> download the `app-debug` artifact (`app-debug.apk`).
* **Local:** open in Android Studio (Koala+), or run `gradle assembleDebug` (Gradle 8.7, JDK 17).
  APK: `app/build/outputs/apk/debug/app-debug.apk`.

## Controls
* **FIRE** (right) - hold to auto-fire. Crosshair turns red when near a drone.
* **RELOAD** (left) - eject, insert, rack automatically.
* **Swipe DOWN on the grip/magazine zone** - eject the cell. **Swipe UP** - insert a fresh one (auto-inserts after 3 s).
* Tap anywhere on game over to restart.

## Where to put your art and audio
Sprites go in `app/src/main/res/drawable/` (lowercase file names, PNG with transparency):

| File | Used for |
|---|---|
| `gun_body.png` | main weapon (muzzle on the LEFT) |
| `gun_mag.png` | magazine, drawn behind the body |
| `gun_slide.png` | slide / upper receiver, drawn in front |
| `muzzle_flash.png` | flash (origin on its RIGHT-center edge) |
| `drone_enemy.png`, `drone_hit.png` (optional) | enemy + hit flash |

Any missing sprite is replaced by a programmatic vector shape, and PNGs with empty borders are auto-trimmed
at load time. If `drone_hit.png` is missing, a white-flash version of the drone is generated.

Audio goes in `app/src/main/res/raw/` (`.mp3`, `.wav` or `.ogg`):
`sfx_laser_shot`, `sfx_hit`, `sfx_mag_out`, `sfx_mag_in`, `sfx_slide_rack`, `sfx_empty`, `sfx_damage`,
plus optional `sfx_explosion`. Missing ones are synthesized (22.05 kHz mono WAV), cached in the app cache dir and
loaded into a SoundPool.

## Alignment constants (top of `LaserGameView.java`)
All values are fractions of the scaled `gun_body` (x * width, y * height, origin = top-left).

| Constant | Default | Meaning |
|---|---|---|
| `MUZZLE_X / MUZZLE_Y` | 0.04 / 0.41 | barrel tip: tracer start + flash anchor |
| `FLASH_W` | 0.55 | flash width (x gun width) |
| `RECOIL_PIV_X / _Y` | 0.85 / 0.80 | recoil rotation pivot (grip) |
| `MAG_H` | 0.56 | magazine height (x gun height) |
| `MAG_CX` | 0.80 | seated magazine center X |
| `MAG_BOTTOM` | 1.00 | seated magazine bottom Y |
| `MAG_AXIS_DEG` | 14 | slide-out angle from vertical (match the grip slope) |
| `MAG_TRAVEL` | 0.95 | eject distance (x gun height) |
| `SLIDE_W` | 0.70 | slide width (x gun width) |
| `SLIDE_X / SLIDE_Y` | 0.21 / -0.15 | slide top-left |
| `SLIDE_AXIS_DEG` | 14 | rail slope (rack direction) |
| `SLIDE_TRAVEL` | 0.16 | rack distance (x gun width) |
| `MAGZONE_L/T/R/B` | 0.55 / 0.45 / 1.05 / 1.60 | swipe zone around the grip |
| `GUN_WIDTH_FRAC`, `GUN_RIGHT_FRAC`, `GUN_BOTTOM_FRAC` | 0.31 / 0.80 / 0.80 | on-screen gun size/position |
| `PARALLAX_SIGN_X / _Y` | 1 / 1 | set to -1 if gyro parallax moves the wrong way |

The defaults are already tuned for the bundled sprites.
