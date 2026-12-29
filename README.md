<p align="center">
  <img src="store/readme/banner-gauge.svg" width="100%" alt="Roam, a GPS speedometer">
</p>

<p align="center">
  Your speed in big digits on a black screen, for Android phones with OLED.<br>
  It keeps moving to a new place, so your screen doesn't wear in one spot.
</p>

<p align="center">
  <a href="https://play.google.com/store/apps/details?id=com.nic.roam"><picture><source media="(prefers-color-scheme: dark)" srcset="store/readme/get-google-play-dark.svg"><img src="store/readme/get-google-play-light.svg" width="32%" alt="Get Roam on Google Play"></picture></a>
  <a href="https://f-droid.org/packages/com.nic.roam"><picture><source media="(prefers-color-scheme: dark)" srcset="store/readme/get-f-droid-dark.svg"><img src="store/readme/get-f-droid-light.svg" width="32%" alt="Get Roam on F-Droid"></picture></a>
  <a href="../../releases/latest"><picture><source media="(prefers-color-scheme: dark)" srcset="store/readme/get-github-dark.svg"><img src="store/readme/get-github-light.svg" width="32%" alt="Download the APK from GitHub"></picture></a>
</p>

### It moves

<img src="store/readme/hour.svg" width="100%" alt="Twenty spots the readout can visit in an hour, one of them lit">

Leaving a map open all day just to see your speed is how OLED screens burn in. Roam slides the number to a new spot every 1 to 10 minutes and spreads the spots evenly over the screen. The digits can also drift slowly in colour, and black pixels are off.

### Solid, outline, any of seven colours

<img src="store/readme/digits.png" width="100%" alt="Solid and outline digits, the seven digit colours, and the trip lines under the speed">

The small lines are optional: max speed, moving average, distance and compass heading.

### Settings in your colour

<img src="store/readme/app-colours.png" width="100%" alt="The settings page in all eight app colours">

### No ads, no tracking, no network

Roam can't go online at all. The only permission is location, used for the GPS speed. The APK is under 100 KB.

<p align="center">
  <a href="../../releases/latest"><picture><source media="(prefers-color-scheme: dark)" srcset="https://img.shields.io/github/v/release/Nicsilver/roam?label=version&style=flat-square&labelColor=2B2B2B&color=F1F0EC"><img alt="Latest version" src="https://img.shields.io/github/v/release/Nicsilver/roam?label=version&style=flat-square&labelColor=000000&color=6E6E6E"></picture></a>
  <a href="../../releases"><picture><source media="(prefers-color-scheme: dark)" srcset="https://img.shields.io/github/downloads/Nicsilver/roam/total?label=GitHub%20downloads&style=flat-square&labelColor=2B2B2B&color=F1F0EC"><img alt="Downloads from GitHub" src="https://img.shields.io/github/downloads/Nicsilver/roam/total?label=GitHub%20downloads&style=flat-square&labelColor=000000&color=6E6E6E"></picture></a>
  <a href="https://play.google.com/store/apps/details?id=com.nic.roam"><picture><source media="(prefers-color-scheme: dark)" srcset="https://img.shields.io/badge/Android-8%20and%20up-6E6E6E?style=flat-square&labelColor=2B2B2B&color=F1F0EC"><img alt="Android 8 and up" src="https://img.shields.io/badge/Android-8%20and%20up-6E6E6E?style=flat-square&labelColor=000000&color=6E6E6E"></picture></a>
  <a href="LICENSE"><picture><source media="(prefers-color-scheme: dark)" srcset="https://img.shields.io/github/license/Nicsilver/roam?label=licence&style=flat-square&labelColor=2B2B2B&color=F1F0EC"><img alt="Licence: AGPL-3.0" src="https://img.shields.io/github/license/Nicsilver/roam?label=licence&style=flat-square&labelColor=000000&color=6E6E6E"></picture></a>
</p>

<details>
<summary><b>Everything it does</b></summary>

- Speed in km/h, mph or knots, with one decimal if you want it
- Trip lines: max speed, moving average and distance. The trip survives a restart and starts over after 4 hours away. Only what you ride with Roam on screen is counted.
- Compass heading
- Moves every 1 to 10 minutes. Each new spot is far from the last one.
- Solid or outline digits. Outline lights far fewer pixels.
- Colour drift: the digits slowly shift hue, so no single subpixel carries the whole load
- Brightness inside the app, without touching your phone's own setting
- Size sliders for the speed and for the small lines
- HUD mirror: lay the phone flat under the windshield and read the speed in the glass
- The screen stays awake while the app is open

</details>

<details>
<summary><b>Build and release</b></summary>

You need JDK 17 or newer and the Android SDK.

```
./gradlew assembleDebug
```

The APK ends up in `app/build/outputs/apk/debug/`.

Push a version tag:

```
git tag v1.1.0
git push origin v1.1.0
```

GitHub Actions builds the signed APK and AAB, attaches them to a GitHub release and publishes the AAB to Google Play. The release notes come from `fastlane/.../changelogs/<versionCode>.txt`.

</details>

The licence is [AGPL-3.0](LICENSE). The [privacy policy](PRIVACY.md) is short.
