# Changelog

## 1.1.2

- Keep vibration running with background and lock-screen playback through the media session.
- Keep the CPU awake during local playback so audio and haptics continue while the screen is off.

## 1.1.1

- Add a logarithmic or linear intensity curve. The logarithmic curve keeps quiet passages light and gives loud beats more contrast.
- Fold the separate audio delay into the sync offset. The offset now runs from -200 ms to 500 ms, and older saved settings keep their delay.

## 1.1.0

- Stream continuous melody phrases as 20 ms amplitude waveforms, so rises, holds, and fades are not limited by HE 1.0 four-point curves.
- Resume vibration inside an active melody phrase after a seek.
- Require Android haptic playback support before using the audio-coupled hardware path.
- Reuse the Xiaomi atomic effect player and release it before standard Android waveforms.

## 1.0.0

- Play local audio with bass-synced vibration, adjustable settings, background playback, and analysis bands.
- Add MiHaptic and audio-coupled output, smart analysis, a haptic telemetry view, and melody feel with strength up to 200 percent.
