# BYD Extend

**English** | [Українська](README.uk.md)

![BYD Extend icon](docs/images/byd-extend.png)

BYD Extend adds blind-zone, parking and reverse cameras, a rearview mirror, a distance widget and turn-signal assistance to compatible BYD vehicles. While parked, you can record motion events, display warnings on the tablet and view cameras from a phone or computer.

**This independent app does not replace vehicle safety systems. The turn-signal guard and thank-you flash can operate the indicators. Configure and test features only while parked.**

- **Compatibility:** primarily tested on the Chinese-market BYD Sea Lion 07 EV 2025 with DiLink 5.0. Features on other models and firmware, including instrument-cluster output, are not guaranteed.
- **Download:** [latest GitHub release](https://github.com/sunlixWhyNotAvailable/byd-turnsignal-cameraview/releases/latest).
- **Package:** `com.byd.extend` — a separate application from the older BYD Turn Signal.
- **Help:** [ADB requirements](#which-functions-need-adb) · [Remote cameras](#remote-camera-viewing-setup-and-everyday-use) · [Troubleshooting](#troubleshooting) · [Report a problem](#report-a-problem).

## Contents

- [Installation and first start](#installation-and-first-start)
  - [Which functions need ADB?](#which-functions-need-adb)
  - [Moving from BYD Turn Signal](#moving-from-byd-turn-signal)
- [Everyday use](#everyday-use)
  - [Turn signals](#turn-signals)
  - [Blind-zone cameras](#blind-zone-cameras)
  - [Parking cameras](#parking-cameras)
  - [Distance widget](#distance-widget)
  - [Reverse cameras](#reverse-cameras)
  - [Rearview mirror](#rearview-mirror)
  - [Steering wheel buttons](#steering-wheel-buttons)
  - [Cameras integration](#cameras-integration)
- [Remote camera viewing: setup and everyday use](#remote-camera-viewing-setup-and-everyday-use)
  - [What you need](#what-you-need)
  - [Connectivity while parked](#connectivity-while-parked)
  - [Which method should I choose?](#which-method-should-i-choose)
  - [Using the Extend page (Tailscale and zrok)](#using-the-extend-page-tailscale-and-zrok)
  - [Access, passwords and safe use](#access-passwords-and-safe-use)
- [Optional integrations](#optional-integrations)
  - [Calls](#calls)
  - [Music, lighting, and weather](#music-lighting-and-weather)
  - [AVAS: event sounds, microphone, and engine simulation](#avas-event-sounds-microphone-and-engine-simulation)
  - [Tire pressure sensors (TPMS)](#tire-pressure-sensors-tpms)
- [Presets and diagnostics](#presets-and-diagnostics)
- [Background operation and updates](#background-operation-and-updates)
- [Dialogs and widgets](#dialogs-and-widgets)
- [Debug screens](#debug-screens)
- [Troubleshooting](#troubleshooting)
  - [Report a problem](#report-a-problem)
- [Building from source](#building-from-source)
- [Support the project](#support-the-project)
- [License](#license)

## Installation and first start

The current APK requires ARM64 and Android 8.0 or newer for installation. Individual features also require the corresponding DiLink/OEM APIs; installation alone does not confirm every feature on a model or firmware. You need permission to install APK files. Local ADB is required for the functions listed below, not for every screen or feature. It lets the app start privileged helper processes and perform system operations.

1. Download the **BYD Extend** APK from the release page. If several apps are attached, choose `byd-extend-v<version>.apk`. Compare its SHA-256 checksum with the published value when available.
2. Install and open the app while parked.
3. Follow the background-work prompt: in DiLink settings, set `Disable background Apps -> BYD Extend` to `OFF`.
4. For ADB-dependent features, enable local ADB using the method supported by your firmware, then accept Android's authorization prompt for BYD Extend. Use `Grant ADB` in Settings to provision the required access.
5. Grant the requested permissions: camera access for camera views, display over other apps for widgets, location for weather, and microphone access for exterior speech. Steering-wheel actions and some integrations also need the app's Accessibility service; follow the permission status in Settings.
6. Enable `Boot runtime service` if you want automatic startup and recovery. Configure only the features you need.
7. Check each camera's source, orientation, placement, and calibration before relying on its view.

**ADB recovery is not an initial unlock.** It requires an already authorized key and the necessary system permission. It cannot authorize a fresh installation while all ADB access is closed. Firmware updates and tablet resets can require setup again.

### Which functions need ADB?

Here, **Yes** means authorized local ADB is needed to start/restart a privileged helper or perform the specified operation. An already running helper can continue communicating with the app without a permanent ADB connection, but starting it again after a reboot, failure, or replacement requires ADB. A laptop does **not** need to remain connected.

| Function | Is authorized ADB needed? |
| --- | --- |
| Turn-signal guard, manual controls and thank-you flash | **Yes** to start the vehicle-control helper. A steering wheel shortcut also requires Accessibility. |
| Blind-zone, parking, reverse, and mirror camera output | **Yes**, to start/restart camera and vehicle-state helpers, including the normal in-app camera preview. This applies to tablet and instrument-cluster output. |
| Distance widget | **Yes** to start the helper that receives ADAS and parking sensor data. |
| Tire pressure sensors (TPMS) | **Yes** to start the helper for reading, registering and restoring IDs. **No** to manage local sets. |
| Cameras integration: Motion warnings, recording and remote viewing | **Yes**, to start/restart the relevant helpers. Remote viewing also needs the vehicle's internet connection; the phone/PC viewer does not need ADB. Playing already saved local videos does not need a live camera source. |
| Music metadata, visualization/lighting, and steering-wheel player routing | **Yes**, to start/restart the music helper. Player routing also needs Accessibility. |
| AVAS event sounds, file audition, exterior microphone speech, and engine simulation | **Yes**, to start/restart the audio helper. Microphone speech additionally needs microphone permission and the app's connected Accessibility service. |
| SOS and Help calls | **Yes** to start the helper. A connected Bluetooth phone and access to button events are also required. |
| Weather retrieval and updating the stock weather card | **No** for routine updates on supported firmware. Location permission, internet, and access to the stock weather provider are required. Intercepting the stock weather Refresh button also needs Accessibility. |
| Steering wheel gestures | **No** for receiving events through an already connected Accessibility service. **Yes** to start the helper that replays a native action. The assigned function has its own requirements. |
| Language/theme, editing saved settings, and camera-preset JSON import/export | **No** for local configuration and file operations. Applying them to a live camera or vehicle function still requires its working helper. |
| Update checks/downloads and the Support dialog | **No**. Network access and Android's APK-install permission are needed where applicable; hint widgets need overlay permission. |
| Automatic permission setup, including WRITE_SECURE_SETTINGS and Accessibility | **Yes**. An already granted permission is not the same as a currently available ADB connection. |
| Importing settings from BYD Turn Signal | **Yes**, to read the old app's data and complete the runtime handover. This is separate from loading a camera-preset JSON file. |
| Sharing/saving the app's own local diagnostic files | **No** for those files. Export still attempts the system collectors; without ADB, unavailable sections are marked and the archive is incomplete. |
| Full-system logcat snapshot, exporting continuous-logcat history, and compatibility collection | **Yes**, to read system data through the shell. Starting/restarting the continuous recorder also needs ADB. |

**ADB recovery is a separate case:** it is designed to run while ordinary ADB is unavailable, but needs a previously authorized key and previously granted WRITE_SECURE_SETTINGS. The Wi-Fi recovery path also needs Wi-Fi and any required system consent. It does not replace first-time setup.

ADB authorization does not replace camera, microphone, location, overlay, or Accessibility access. Conversely, granting these Android permissions does not make helper-dependent functions ADB-free.

### Moving from BYD Turn Signal

BYD Extend installs separately; it does not overwrite BYD Turn Signal. The first-start flow offers settings import, and the same action is available later in Settings.

Keep the old app installed until import succeeds. Import requires authorized ADB and access to the old app's data. It transfers settings and calibration, not Android permissions or ADB authorization. Successful handover stops the old runtime without deleting its app or source data. Do not run both applications as competing camera or turn-signal controllers.

## Everyday use

### Quick guide and developer mail

On a fresh installation, Extend offers a guided tour after the background-app reminder. Open **Quick guide** in the header at any time to replay the tour or search for one topic. Examples use demonstration data and leave your settings intact.

**Mail** is optional. Read the disclosure in its settings before registering. Registration sends a DiLink ID for mailbox binding and quotas, your nickname, an optional vehicle description and the app version. Extend keeps the mailbox and messages in private, device-local storage outside Android backups. Registration uses the same DiLink identification method as BYD HUD. Each app has its own mailbox. Reading a letter for the first time sends one read receipt. Marking it unread affects the local list only.

Automatic exchange runs with the vehicle and screen on. Announcements default to on at signup. Banners default to off and wait while the quick guide, tablet lock or reversing cameras are active. Tap a banner to dismiss it without reading the letter. You can withdraw consent offline. Extend stops the exchange locally, keeps delivered messages and synchronizes the withdrawal first when connectivity returns. Diagnostic ZIP sharing remains separate.

The interface supports English, Ukrainian, Simplified Chinese, and Russian, with dark and light themes. A new installation starts in English; the language selector is independent of the tablet's language.

### Turn signals

In **BYD integrations → Turn signals**, set the steering angle, return-to-centre range, delay and speed limit. Manual controls are in Debug when the guard is off and the selector is in P.

Under **Thank-you flash**, assign a button, gesture and number of flashes. If an indicator is flashing, the sequence starts between flashes. Operating the stalk or hazard button cancels the sequence.

This feature depends on valid vehicle telemetry and compatible BYD controls. It is not a lane-change assistant; always check the actual indicators and surroundings.

The 1.14.1 examples use the English dark-theme Preview. Long pages combine several screenshots. Vehicle readings, contacts, recordings and check results are examples.

![BYD Extend turn-signal settings](docs/screenshots/en/turn-signals.png)

### Blind-zone cameras

Configure the rear and front groups independently: enable the required views, choose their activation conditions, and adjust tablet or instrument-cluster placement.

- Available conditions include turn signals, speed, steering angle, and blind-spot detection where the vehicle supplies those signals.
- `Keep camera visible` can retain the corresponding view for **1–5 seconds** after a short turn signal; the default duration is three seconds.
- `Do not show while panorama is open` applies **only to tablet output**, not the instrument cluster.
- Adjust image crop, correction strength, rotation, mirroring, dimensions, and border for each view.

![BYD Extend blind-zone cameras](docs/screenshots/en/blind-zones.png)

<details>
<summary>Placement and calibration</summary>

#### Placement

![Blind-zone cameras — Placement](docs/screenshots/en/blind-zones-placement.png)

#### Calibration: original

![Blind-zone cameras — Calibration: original](docs/screenshots/en/blind-zones-calibration.png)

#### Calibration: correction

![Blind-zone cameras — Calibration: correction](docs/screenshots/en/blind-zones-correction.png)

#### Calibration: output

![Blind-zone cameras — Calibration: output](docs/screenshots/en/blind-zones-output.png)

</details>

### Parking cameras

Select the views you need and configure their distance and speed thresholds. Automatic activation requires compatible proximity and speed telemetry; support can differ between vehicles.

Each camera has its own visual settings. These views supplement the stock cameras and parking sensors, not replace them.

![BYD Extend parking cameras](docs/screenshots/en/parking.png)

<details>
<summary>Placement and calibration</summary>

#### Placement

![Parking cameras — Placement](docs/screenshots/en/parking-placement.png)

#### Calibration: original

![Parking cameras — Calibration: original](docs/screenshots/en/parking-calibration.png)

#### Calibration: correction

![Parking cameras — Calibration: correction](docs/screenshots/en/parking-correction.png)

#### Calibration: output

![Parking cameras — Calibration: output](docs/screenshots/en/parking-output.png)

</details>

### Distance widget

Open **Distance widget** and select the tablet or instrument cluster. **Always** keeps the widget visible. **Obstacles** displays it when an object enters a configured zone. Each display has its own position and appearance.

Choose the upper limit in centimetres and the colour for each zone. Adjacent ranges share a boundary. **Calibration** adjusts the front, rear, left and right ADAS distances separately. Parking sensor readings remain unchanged.

<details>
<summary>Appearance, zones and adjustments</summary>

![Distance zones and an example on the cluster](docs/screenshots/en/distance.png)

![ADAS adjustments for the four directions](docs/screenshots/en/distance-calibration.png)

</details>

### Reverse cameras

In **Reverse cameras**, turn on **Enable reverse view**. Choose the elements of the composition and arrange them in the preview. Set sizes and positions separately for the tablet and cluster. Enable front camera integration to configure the front view as well.

- Entering Reverse requests the rear views without waiting for the stock panorama window.
- **Switch cameras by gear** has four choices. **No** leaves switching to you. **Native only** changes the vehicle panorama, **Ours only** changes Extend views, and **Both** changes both. D selects the front view and R selects the rear.
- **Native only** works without a front view configured in Extend. For **Ours only** or **Both**, enable front integration for at least one camera. Other Extend views stay rear-facing. Native panorama control depends on the firmware.
- The selector widget and a learned steering-wheel button can switch an active composition manually. The button uses a single short press and does not open an inactive composition.
- Background, camera, and selector-widget borders are configurable.

For fullscreen cluster output, check **Settings → Camera output settings**. The reverse profile also has its own control for switching the cluster display on activation.

![BYD Extend reverse-camera composition](docs/screenshots/en/reverse-placement.png)

<details>
<summary>Reverse-camera parameters and calibration</summary>

#### Parameters

![Reverse cameras — parameters](docs/screenshots/en/reverse.png)

#### Calibration: original

![Reverse cameras — Calibration: original](docs/screenshots/en/reverse-calibration.png)

#### Calibration: correction

![Reverse cameras — Calibration: correction](docs/screenshots/en/reverse-correction.png)

#### Calibration: output

![Reverse cameras — Calibration: output](docs/screenshots/en/reverse-output.png)

</details>

### Rearview mirror

The independent mirror widget displays a rear camera on the tablet or a supported instrument cluster. Optional front integration adds a separately calibrated front view.

Drag the visible widget to move it. Hold it for **one second** to hide it until the app is opened again. Taps inside the visible widget do not pass through to apps underneath. The widget is hidden while BYD Extend is in the foreground.

Learn separate button actions for switching front/rear and showing/hiding the widget, with **Single, Hold, or Double** gestures. `Restore when opening the app` controls whether a widget hidden by a button returns automatically. Panorama suppression applies only to tablet output.

Assigned buttons can replace their original actions. Reset a binding to release it; recognition depends on which key events the firmware exposes.

![BYD Extend rearview-mirror settings](docs/screenshots/en/mirror.png)

<details>
<summary>Placement and calibration</summary>

#### Placement

![Rearview mirror — Placement](docs/screenshots/en/mirror-placement.png)

#### Calibration: original

![Rearview mirror — Calibration: original](docs/screenshots/en/mirror-calibration.png)

#### Calibration: correction

![Rearview mirror — Calibration: correction](docs/screenshots/en/mirror-correction.png)

#### Calibration: output

![Rearview mirror — Calibration: output](docs/screenshots/en/mirror-output.png)

</details>

### Steering wheel buttons

1. Open **Settings → Steering wheel buttons → Learn a button**.
2. Press and release the button once, then confirm its code. This step is required.
3. Try a double press and a long press. Select **Skip** if a gesture has no separate native action or the vehicle does not report it. A custom name is optional.
4. Choose the button and gesture in the feature you want to control. The pencil repeats training. The bin removes training while keeping existing assignments.

<details>
<summary>Saved buttons and the first training step</summary>

![Steering wheel button list](docs/screenshots/en/steering-keys.png)

![Learning a short press](docs/screenshots/en/steering-training.png)

</details>

### Cameras integration

Open **BYD integrations → Cameras**. The tabs appear in this order.

1. **Video recording** saves Motion events with a pre-event and post-event buffer, optional audio, storage limits and an archive. Choose **Off**, **Once** or **Always**. **Once** covers the next parking session or the current one if the vehicle is already off. It resets to **Off** when you switch the vehicle on again.
2. **Tablet display** shows your selected warning when motion is detected with the vehicle off and the lock condition met. By default, video recording must also be enabled and permitted. To display warnings independently, turn off **Enable only while Video recording is active**.
3. **Remote viewing** lets you connect from a phone or computer even when both other features are off.

Tablet display and recording keep camera-related components active while parked and consume battery. Remote live viewing also consumes battery and data while connected. Do not assume consumption is identical to OEM Sentry.

The **floating recording widget** appears only when both the vehicle and screen are on. Tap it to choose a mode or drag it to reposition it. Hold for one second to hide it until you reopen Extend. Hiding it preserves your recording mode.

Use **Check operation** with the vehicle on to check system access, camera frames and the detector. The app saves a three-second video and deletes it. This check does not wake the screen or display a warning. If the firmware lacks a compatible Motion detector, motion alerts and event recording are unavailable. You can still use remote viewing and manage the archive.

<details>
<summary>Recording, floating widget, tablet warnings and battery limits</summary>

![Cameras — recording, storage and archive](docs/screenshots/en/cameras-recording.png)

![Recording mode menu on the floating widget](docs/screenshots/en/recording-widget.png)

![Cameras — tablet warning and shared charge limits](docs/screenshots/en/cameras-tablet.png)

| Shared charge limit | Range | Default |
| --- | --- | --- |
| SOC | 10–90% in 1% steps | 20% |
| 12 V battery or 12 V supply | 12.0–13.0 V in 0.1 V steps | 12.4 V |

You can disable the SOC and voltage limits independently. For voltage, select the 12 V battery (default), the 12 V supply or no voltage monitoring. Each source has its own threshold.

When any enabled reading reaches or falls below its limit, Extend finishes the current clip and pauses recording, tablet warnings and remote viewing. Driving cameras and saved switches are unaffected. Each triggered limit must clear before normal operation resumes.

- SOC must rise **above** the threshold.
- Voltage must stay at least **0.2 V above** the threshold for at least **5 seconds**. At a 12.4 V threshold, recovery starts at 12.6 V. Invalid readings or a gap over 10 seconds restart the recovery window.

A missing reading cannot clear a confirmed stop. If that limit has never triggered, Extend warns that protection for the missing reading is unavailable.

</details>

<details>
<summary>Recordings and playback on the tablet</summary>

Open the archive under **Video recording** and select a date and storage location. Each thumbnail shows the duration and any yellow or red event counts. Tap to play a clip or hold to select multiple clips for deletion.

![Motion calendar, filters and recordings](docs/screenshots/en/motion-archive.png)

Choose the composition or an individual camera in the player. Older clips without a saved camera order support composition only. Red markers appear above yellow markers where they overlap.

![Camera selection, event markers and playback speed](docs/screenshots/en/motion-player.png)

Motion storage limits and automatic cleanup of the native recorder are separate settings. For the native recorder, Extend removes the oldest completed regular clips listed in its index. It leaves protected clips, emergency recordings, Sentry videos and unindexed files in place.

</details>

## Remote camera viewing: setup and everyday use

### What you need

**On the vehicle:**

- BYD Extend set up with authorized local ADB, working camera/helper access and the required permissions. A laptop does **not** have to remain connected.
- Internet that remains available **after you leave the vehicle**: for example, the vehicle's own mobile connection or a Wi-Fi connection that stays in range. A hotspot on the phone you take away will not do.
- Background operation allowed in DiLink. For unattended recovery, enable Extend's Boot runtime service and complete the background/ADB setup described above.
- Turn on the switch in the **Cameras → Remote viewing** header. Configure a provider and check the battery and voltage limits.
- Compatible camera firmware and a hardware H.264 encoder; there is no software-encoding fallback. A parked vehicle can be viewed only while its Android/network/helper path remains reachable. A link cannot wake a completely offline vehicle; recovery after deep sleep or reboot is not guaranteed on every firmware.

**On your phone or computer:** internet and a current browser with video playback support. No Extend APK is needed there. Only **private Tailscale Serve** additionally requires a connected Tailscale client with permission to reach the vehicle.

All three transports are embedded in Extend: do not install a second tunnel app on the car just for these instructions, open router ports, or set up a website/GitHub Pages. The viewing URL is an access address, not cloud storage. Traffic counts against the car's data allowance; provider availability and limits also apply.

### Connectivity while parked

Find cellular recovery under **Cameras → Remote viewing**. This setting applies to all viewing methods.

- **Off** leaves connectivity to the vehicle. Choose this if the car already stays online while parked.
- **APN2** wakes the tablet to restore connectivity. You can have the screen turn off automatically after recovery.
- **APN3** on supported firmware routes IPv4 traffic without waking the tablet. It runs with the vehicle off when neither Wi-Fi nor APN2 is available. Extend returns to the regular Android connection when Wi-Fi or APN2 returns or you switch the vehicle on.

The APN3 check confirms service availability. To check internet access, open the viewer after switching the vehicle off. Other apps that reroute traffic may interfere with APN3.

### Which method should I choose?

| Method | Setup on the vehicle | Phone / computer | What you get |
| --- | --- | --- | --- |
| **VDO.Ninja** | Stream ID and viewer password, no provider account | Browser and password, no VPN | Easiest setup. Live composition in the VDO player with automatic quality. No Extend page, individual camera selector, archive or mode controls. |
| **Tailscale · Serve** | Tailscale account, approve the vehicle, MagicDNS + HTTPS | Tailscale connected to the same permitted private network, then browser | Extend's **Live / Recordings** page; access stays within your tailnet. |
| **Tailscale · Funnel** | Same account, plus Funnel permission and viewer password | Browser + password; VPN not required | The same Extend page through a public HTTPS address. |
| **zrok** | myzrok account token + connection name + viewer password | Browser + password; no VPN or zrok installation | The same Extend page through a public HTTPS address. |

“VDO works out of the box” means **no separate provider account or VPN setup**—it still needs internet, enabled viewing and a password. Serve is useful when you want private-network access; Funnel/zrok when you want to use an ordinary browser without joining that network.

The screenshots below are **Preview demonstrations**, not working vehicle links or evidence of real authorization. EN/UK images use the dark theme; scrollable screens are stitched.

<details>
<summary>VDO.Ninja — quickest setup, live composition only</summary>

**On the vehicle**

1. Open **BYD integrations → Cameras → Remote viewing**, enable viewing and select **VDO.Ninja**. On the tablet, choose whether to include available interior cameras in the composition.
2. Enter a **Stream ID**, or press **Generate ID**. You choose this ID in Extend; you do not need to copy an account/device ID from VDO. If reusing your own stream ID, paste only its value—not a complete VDO link. Your own ID may contain **1–64 Latin letters, digits or underscores**; no spaces/hyphens. It is case-sensitive.
3. Enter a **Viewer password**: **1–49 Latin letters or digits**, case-sensitive; no spaces or punctuation. These are VDO's format limits, not a recommendation to use a short password. Use a long, unique password. [VDO password reference](https://docs.vdo.ninja/advanced-settings/setup-parameters/and-password).
4. Press **Authorize**. For VDO this connects the saved stream configuration; there is no account sign-in page. Typing in a field alone does not authorize it.
5. Wait for **Ready to start viewing** and an actual viewer link. Use **Copy link** or **QR code**.

**On the phone / computer**

1. Scan the QR code on your phone, or transfer the copied link to your computer and open it in a browser.
2. Enter the **same viewer password**. Extend already prepares the password prompt; do not edit the URL or append a password yourself.
3. Wait for the live composition. If the browser requests a tap to start video, tap it.
4. Use VDO's **Hang Up** button to disconnect, or close the viewing tab.

![VDO.Ninja settings in Preview](docs/screenshots/en/cameras-vdo.png)

</details>

<details>
<summary>Tailscale Serve — private access from your own devices</summary>

**Account and phone / computer**

1. Create/sign in to a [Tailscale account](https://tailscale.com/). Its private network is called a **tailnet**.
2. In the [DNS settings](https://login.tailscale.com/admin/dns), enable **MagicDNS** and **HTTPS Certificates**. HTTPS publishes the device/domain name in certificate-transparency records: use a neutral name, not your registration plate or other private information. [HTTPS setup](https://tailscale.com/docs/how-to/set-up-https-certificates).
3. Install Tailscale on each phone/computer you will use, sign in to the permitted tailnet and connect it. Your access rules must allow that device/user to reach the vehicle's HTTPS service (port 443); avoid unnecessarily opening the whole network. [Serve access rules](https://tailscale.com/docs/features/tailscale-serve).

**On the vehicle**

1. Enable **Remote viewing**, select **Tailscale**, then **Private · Serve**.
2. Choose a neutral **Vehicle device name**, such as `byd-car`: **1–63 lowercase Latin letters, digits or hyphens**, no leading/trailing hyphen. This names the vehicle; it is not the ID/name of your phone or computer. **Do not copy an auth key, API key, IP address or device ID from Tailscale into this field.** Both Serve and Funnel use the browser approval in the next step, not a pasted token.
3. Press **Authorize**. Complete sign-in and device approval on the Tailscale page opened in the browser. If your tailnet requires administrator approval, complete that too.
4. Return to Extend and wait for the ready status and HTTPS link. **Browser approval alone is not confirmation that the tunnel is ready.**

**To view**

Keep Tailscale connected on the phone/computer, open the copied link or scan the QR code, and use Extend's page. Serve uses tailnet identity/access policy instead of an Extend viewer password.

![Private Tailscale Serve settings in Preview](docs/screenshots/en/cameras-tailscale-serve.png)

</details>

<details>
<summary>Tailscale Funnel — public link protected by a viewer password</summary>

1. Complete the Tailscale account, MagicDNS, HTTPS and vehicle-approval steps above.
2. In Tailscale's **Access controls**, allow the `funnel` node attribute for the account or tag that owns the vehicle. An administrator can use **Add Funnel to policy**; do not replace the entire policy or grant unrelated permissions. Authorizing the vehicle does not grant this capability by itself. [Funnel requirements and policy](https://tailscale.com/docs/features/tailscale-funnel).
3. On the vehicle, select **Public · Funnel** and set a strong, non-empty **Viewer password**.
4. Press **Authorize** for initial setup, or **Apply connection settings** when changing an already authorized profile. Wait for ready status; while changes are pending, the old link is not a confirmation of the new mode.
5. On your phone/computer, open the displayed HTTPS link and enter the viewer password. Tailscale VPN is **not required**. In Funnel mode, access through an already connected tailnet is also accepted, but still requires the viewer password.

**Serve and Funnel share a Tailscale identity/address, but only the applied mode is active.** The same URL does not mean both modes are enabled. Selecting a different provider in the form is different from applying a new Tailscale mode. Public DNS may take time to propagate when Funnel is first enabled.

![Public Tailscale Funnel settings in Preview](docs/screenshots/en/cameras-tailscale-funnel.png)

</details>

<details>
<summary>zrok — public viewing without a VPN client</summary>

**On the phone / computer**

1. Sign in to [myzrok.io](https://myzrok.io/).
2. Click the **zrok icon in the left sidebar** to open the API console, then the green **CLICK HERE TO GET STARTED!** button. In **step 2** of that wizard, copy the **account token**. This build uses the zrok **v2** service (`api-v2.zrok.io`). [Official token instructions](https://netfoundry.io/docs/zrok/get-started/get-token/).
3. Transfer **only the token value** to the vehicle's **Account token** field. If shown as `zrok2 enable YOUR_ACCOUNT_TOKEN`, copy only the value in place of `YOUR_ACCOUNT_TOKEN`—not the command, spaces, quotes or the placeholder itself. Do not use an environment ID (`EnvZId`), share ID/token, viewing URL, myzrok password or token from the older service. You do not need to run that command: Extend enables its own environment when you press **Authorize**. [Token versus environment](https://netfoundry.io/docs/zrok/get-started/enable-env/).

**On the vehicle**

1. Enable **Remote viewing**, select **Zrok** and enter that **Account token**. Treat it as a secret: never send it to viewers or include it in screenshots.
2. Choose a **Connection name**, for example `byd-car`: **1–63 lowercase Latin letters, digits or hyphens**, no hyphen at either end. This is your label for the connection, not another ID to copy from zrok.
3. Set a separate, strong **Viewer password**. This is what you enter when opening the page; it is not your myzrok password or account token.
4. Press **Authorize**. Extend registers the vehicle and prepares the viewing link. There is no second browser sign-in or separate “Start viewing” step.
5. Wait for ready status, then copy the link or display its QR code.

**To view**

Open the link in a phone/computer browser and enter the viewer password. No zrok program or VPN is needed on the viewing device. Extend reuses its saved publication across ordinary reconnects; revoking/replacing access can change the link, so use the current one shown in the app.

![zrok settings in Preview](docs/screenshots/en/cameras-zrok.png)

</details>

### Using the Extend page (Tailscale and zrok)

The page uses the language and theme selected in Extend.

- **Live** shows the full composition, exterior or interior cameras, or an individual available view. Switching changes the picture in the current stream. Watching live video is silent and does not start recording.
- **Viewing quality** defaults to **Auto**. Extend starts at low quality and adapts to the connection. Try **Low** if the picture stalls. **Medium** and **High** need a steadier connection. **Initial view** chooses what you see on the next connection.
- **Recordings:** select a date in the calendar and a recording. Use the event timeline, seek, playback speed and fullscreen controls. Red event markers take priority where they overlap yellow ones. Recorded audio plays when present. Only Extend recordings are included—not OEM Sentry. Older videos without saved camera order support Composition only. Opening the archive does not start live cameras.
- **Car modes** appear on the right on a computer and in an expandable panel on a phone. You can change the tablet warning, recording mode and sensitivity, cabin mirroring, video quality and initial view. The vehicle saves these settings. Power, lock, recording permissions and charge limits still apply. Grant any missing recording permissions on the tablet.
- **Disconnect:** press **End session** or close the tab. Viewing-owned resources are released; recording or other camera consumers remain active if independently enabled.

The examples below show the shared **Tailscale (Serve/Funnel) and zrok** page on a computer and a phone. They use the current web interface in the dark theme, with **illustrated camera frames and demonstration recordings**, not footage from a vehicle. The provider label shown is Tailscale; zrok has the same controls. VDO uses its own player instead.

<details>
<summary>PC / laptop examples — Live and Recordings</summary>

**Live** with camera selection and the car modes panel on the right.

![Desktop camera page: live composition with camera selection and vehicle-mode switches; demonstration data](docs/screenshots/en/viewer-desktop-live.png)

**Recordings:** calendar, thumbnails and yellow/red event counts.

![Desktop recording archive with calendar and video thumbnails; demonstration data](docs/screenshots/en/viewer-desktop-archive.png)

</details>

<details>
<summary>Phone examples — Live and Recordings</summary>

On a phone, expand the car modes panel to change the settings saved on the tablet.

![Phone live camera page with collapsed vehicle-mode panel; demonstration data](docs/screenshots/en/viewer-phone-live.png)

![Car modes expanded on a phone](docs/screenshots/en/viewer-phone-modes.png)

![Phone recording archive with calendar and video thumbnails; demonstration data](docs/screenshots/en/viewer-phone-archive.png)

</details>

### Access, passwords and safe use

One saved access/account is kept **per provider**, not per phone/browser. Choosing a provider in the settings form does not disable the other authorized providers. However, **only one viewer session is active across all providers**: a new authenticated viewer replaces the previous one. The Extend page explains the replacement; VDO's stock player controls its own messages.

**Revoke access** affects the selected provider, not all providers. Use it to remove that account/access—not as the normal way to disconnect. To replace a saved account or locked name, revoke the old access first. For a temporary connection error, use **Retry connection** after correcting the cause.

VDO, Funnel and zrok require a viewer password. Use a long, unique password. The link and QR code omit the password. Share it separately and only with people you trust. Tailscale and zrok viewers can also open the Extend archive and change settings in the car modes panel.

Secrets are encrypted using Android Keystore and excluded from settings export/Android backup. Restoring exported settings does not replace provider authorization. External providers still handle connection traffic; public-link protection is not a promise that a sleeping, offline or low-battery vehicle can always be reached.

<details>
<summary>If the page or video does not open</summary>

| Symptom | What to check |
| --- | --- |
| Authorize is disabled | Viewing enabled; valid non-empty name; required password; zrok account token. Entering fields alone does not start authorization. |
| Tailscale approved, but not ready | MagicDNS/HTTPS, any administrator device approval, access policy, and Funnel permission if selected. Check the error in Extend; do not repeatedly revoke a valid account. |
| Serve works only with VPN | Expected: connect the viewer to the permitted tailnet. Use Funnel only if you intentionally want public access. |
| Funnel not reachable after setup | Confirm the applied mode and account capability; allow for DNS propagation. Test once without another VPN to distinguish routing from service failure. |
| Password rejected | Use the viewer password for that provider, not its account password/token. VDO passwords are case-sensitive; check phone auto-capitalization. |
| Page opens, video does not | Check camera/helper status, charge protection, hardware encoding and the vehicle connection. A loaded page does not prove live camera readiness. |
| Worked while parked nearby, unavailable later | Check whether the car lost internet when your hotspot left or Android/network went to sleep. |
| Another device was disconnected | Only one viewer is allowed across providers. Close old viewing tabs before switching devices. |

If it persists, note local time, provider, Serve/Funnel mode, VPN state and exact browser error, then export diagnostic logs. Never include passwords or account tokens in a public issue.

</details>

Thanks to the [OverDrive project](https://github.com/yash-srivastava/Overdrive-release) for these specific technical references:

- **Camera optimization:** direct GPU output to a `SurfaceControl` layer instead of `TextureView`, and sharing one camera-frame source between Motion detection and GPU recording rather than opening duplicate recording streams.
- **Tailscale Serve:** the idea of using userspace Tailscale with Serve to provide private remote access to a local web interface on the vehicle. We adapted this idea for Extend's camera viewer; this credit does not cover Funnel.

These references informed individual optimizations and the Serve approach, not the overall concept of BYD Extend or a port of OverDrive's camera system or viewing interface.

## Optional integrations

Enable these separately under `BYD integrations`.

### Calls

Configure **Hold SOS** and **Hold Help** separately. Connect a phone over Bluetooth, then choose a contact or enter a number. Short numbers and international numbers starting with `+` are supported.

**An enabled assignment replaces the native long-press action for that button.** Leave the corresponding switch off to keep the vehicle’s original call action.

<details>
<summary>Call contact settings</summary>

![Separate SOS and Help settings with an example number](docs/screenshots/en/calls.png)

</details>

### Music, lighting, and weather

- **Music and lighting.** Ambient lighting and metadata, track artwork and the player icon have three independent switches. Artwork and the player icon are on by default. What appears depends on the player and firmware.
- **Exclude from visualization.** Select apps and press **Save**. Visualization pauses when Extend detects playback through media sessions and every identified player is on the exclusion list. It stays active if no source is identified or another player outside the list is playing.
- **Steering-wheel player control:** the optional focus setting targets an eligible opened player. It does not automatically start playback and cannot make every third-party player compatible.
- **Engine visualization:** a separate, default-off option controls visualization of engine-only interior audio, not its playback. If other audio is mixed with it, the visualizer cannot isolate the engine from the combined signal.
- **Weather:** update the stock BYD weather card using location and Open-Meteo data. This needs location permission and internet access. The city name depends on the system geocoder; when unavailable, a localized “Current location” label is used.

The new direct method for sending track artwork to the instrument cluster is adapted from [BYD EV Pro](https://evpro.app/): a shell helper passes the PNG file path to the OEM `auto_container` service.

<details>
<summary>Music and weather settings screenshots</summary>

#### Music and lighting

![Music and lighting settings](docs/screenshots/en/music.png)

![Selecting apps to exclude from visualization](docs/screenshots/en/music-exclusions.png)

#### Weather

![Weather integration settings](docs/screenshots/en/weather.png)

</details>

### AVAS: event sounds, microphone, and engine simulation

These optional features use the vehicle's supported audio routes. Start at low volume and observe local rules for exterior sound.

| Feature | How to use it |
| --- | --- |
| Lock, unlock, power-on, and power-off sounds | Import audio files, choose a sound or random selection, and set volume separately for each event. Event sounds play sequentially; power-event profiles can suppress the associated lock/unlock sound. |
| File audition | The note button previews a file through the interior navigation route. This is different from exterior playback and can have a different perceived volume. |
| Microphone speech | Enable the feature, grant microphone access, and use Start/Stop or a learned button to toggle exterior speech. An on-screen microphone indicator remains visible while broadcasting. Noise suppression and echo cancellation are available when supported by Android. |
| Engine simulation | Choose a sound pack, enable exterior and/or interior output, and set their volumes independently. Available packs include V6, V8, V10, four-cylinder, flat-six, and V-twin sounds. |

Ferrari V8 and the Arimo composition font are included in the app. Other engine and font packs download using the arrow beside their names; the progress ring becomes a Stop button while downloading. Packs remain available offline after installation. On update, the app downloads your selected engine and the fonts used in saved compositions over Wi-Fi or mobile data. Your choices stay unchanged: a missing engine waits for its pack, and a missing font temporarily uses Arimo. A cancelled download resumes only when you request it again.

**Sound in P** is on by default. Automatic playback starts when the vehicle confirms **OK**. Turn the option off to start the sound when leaving P and stop it when returning to P. A button press takes priority and can start the sound in P. **Toggle engine sound only with the button** remembers the chosen state across power cycles. Simulated revs follow the pedal at a standstill and available motor and speed signals while moving.

`Test` temporarily overrides live engine playback; `Stop test` returns to the current live state. You do not need to press Test for automatic operation. A learned **Start/stop engine** button can toggle live sound for the current power session, including before OK. If sound is already running, entering OK does not repeat the start sound. In automatic mode, the manual override resets when the vehicle powers off.

High microphone volume can cause acoustic feedback; suppression does not guarantee its removal. AVAS features do not replace the stock pedestrian-warning system, and audible behaviour after vehicle sleep can vary by firmware.

![BYD Extend AVAS audio settings](docs/screenshots/en/avas.png)

### Tire pressure sensors (TPMS)

> **You write sensor IDs to the vehicle at your own risk.** Check each ID against its wheel position before confirming.

Open **BYD integrations → Tire pressure sensors**. Extend reads the four IDs registered in the car. Use **Refresh** to read them again. You need the ADB helper for vehicle operations. To write IDs, turn the car on, stop in P and wait for any diagnostics or vehicle updates to finish.

- **Save set** copies the car's current IDs into a local set. Summer and Winter start empty. Use **Add** for another named set. You can view, edit or delete sets without changing the car.
- **Apply set** shows the differences for all four wheels. Confirm to register the changed IDs. Extend reads all four positions again to verify the result.
- Tap a wheel to enter an ID or drag one wheel onto another to swap them. Each wheel needs a different eight-digit hexadecimal ID (0–9, A–F). Keep leading zeros. **Apply** submits all your edits together after confirmation.
- **Restore** returns to the last successfully applied set or the first IDs read if you have never applied a set. Manual changes and edits to saved sets leave this restore point intact.

After an interruption, use **Refresh** to check what the module accepted. Extend never repeats a write automatically. If only part of the change was applied and Extend recognizes the intermediate state, **Restore** offers the IDs from just before that operation.

Sets and recovery data stay on this tablet. Extend excludes them from export and import. Clearing app data or uninstalling the app removes them.

Extend enables registration for the HE family and seven [specific K1 and HI module revisions from BYDMate](https://github.com/AndyShaman/BYDMate/blob/80539ffbe34aa833a92c0c86f3545d2e52b70d40/app/src/main/kotlin/com/bydmate/app/helper/dtc/TpmsWire.kt#L52-L68). These revisions were identified on the Denza N7, Song L EV 2025, Song Plus EV 2025, Sea Lion 05 EV 2025, Yuan Up 2025, Yuan Plus 2025 and Sea Lion 06 EV. The same model can have a different module. Extend checks the module itself and keeps unrecognized revisions read-only.

A separate probe verified registration on one SL07 and one Denza N7. Other HE revisions and the six additional K1 and HI revisions still need vehicle verification in Extend. Registration changes the IDs stored in the vehicle module. It does not program the physical sensors or verify radio reception.

**Technical reference.** Sensor ID registration and seasonal sets follow the approach used by [BYDMate by AndyShaman](https://github.com/AndyShaman/BYDMate).

## Presets and diagnostics

Open **Settings → Logs**.

- **Camera presets.** Export or load a JSON file with camera placement, calibration, display and border settings. It also stores recording widget settings, cellular recovery preferences and whether warnings depend on recording. Viewer credentials, learned buttons and sound files are excluded.
- **Import settings:** migrate from the older BYD Turn Signal app; this is separate from loading a camera preset.
- **Share** opens the delivery options for a diagnostic ZIP. **Save as…** goes straight to choosing a folder or USB drive. Cancelling the export preserves the original logs.
- **Export configuration** collects system information and available APKs and libraries from the vehicle’s native Sentry system. This package helps investigate firmware compatibility. Share it privately.
- **Record logcat** saves system logs continuously. It is off by default. For more detail in Extend’s own logs, enable **Save extended logs** only while reproducing the issue.

Continuous Logcat can grow to several gigabytes. Stopping the recorder keeps the history. Leave enough space for both the source logs and the ZIP. Clear the logs only after sharing the evidence you need. If continuous recording was off, the system log export covers only the buffer still available at export time.

**Review files before sharing.** System logs and compatibility packages may contain identifiers, locations, and information from other apps. Share only what is needed and do not publish credentials. Weather requests send coordinates to the weather provider; update checks contact GitHub.

![BYD Extend settings and diagnostics](docs/screenshots/en/settings.png)

<details>
<summary>Screenshot: camera output settings</summary>

![General camera output settings](docs/screenshots/en/settings-camera-output.png)

</details>

## Background operation and updates

`Boot runtime service` controls automatic startup and recovery, not whether manually opened features may run. Keep DiLink's background-app restriction disabled for BYD Extend. Use `Shutdown` in Settings to stop the app and its runtime until you open it again.

Automatic ADB recovery requires a previously authorized key and the `WRITE_SECURE_SETTINGS` permission. Extend first tries to restore access through the vehicle’s own service. If that fails, it waits for a Wi-Fi connection to use wireless debugging. The firmware may ask for confirmation.

The app uses notification-listener access for runtime recovery without reading notification contents. Background operation, camera services, and continuous logs can consume power and storage while the vehicle is parked. No Android process survives a kernel reboot; recovery depends on the system and available permissions.

Check for updates manually in Settings or enable automatic checks. The update hint widget requires permission to display over other apps. Once you start a download, closing the dialog leaves it running in the background. When it finishes, Extend opens the system installer if Android permits, waiting for any ADB authorization prompt to finish. You confirm installation. **Shutdown** stops the download and cancels any pending installer launch.

<details>
<summary>Permissions, runtime, and ADB recovery</summary>

### Permissions and runtime

![Permissions, startup, and update settings](docs/screenshots/en/settings-permissions.png)

### ADB recovery

![ADB recovery settings](docs/screenshots/en/adb-recovery.png)

</details>

## Dialogs and widgets

The examples below show the English dark-theme Preview. Version numbers, archive sizes, and progress are demonstration data. Scrollable dialog content is stitched into a single image.

<details>
<summary>ADB recovery reminder</summary>

The reminder editor previews the Wi-Fi prompt and retry action and lets you adjust the widget's appearance and position. It is a reminder for recovery, not a first-time ADB authorization dialog.

![ADB recovery reminder editor](docs/screenshots/en/adb-reminder-dialog.png)

</details>

<details>
<summary>Update-hint widget</summary>

Configure the update hint's appearance, then see how the floating notification of a new version looks. This is separate from the update download dialog.

![Update-hint appearance settings](docs/screenshots/en/update-hint-dialog.png)

![Floating update-hint widget](docs/screenshots/en/update-hint-widget.png)

</details>

<details>
<summary>Learning a steering-wheel button</summary>

Press **Select button…** for the action you want to assign, then press the steering wheel button. For better gesture recognition, use [button training](#steering-wheel-buttons).

![Steering-wheel button-learning dialog](docs/screenshots/en/button-learning-dialog.png)

</details>

<details>
<summary>AVAS sound library</summary>

Choose an imported sound for an event and audition it before assigning it. The library shows the available files and the current selection.

![AVAS sound library](docs/screenshots/en/avas-sound-library-dialog.png)

</details>

<details>
<summary>Sharing logs and export progress</summary>

The 12 and 42 MB choices simulate ZIP sizes in Preview. The app measures the actual archive automatically. The progress dialog shows the current stage, data volume and percentage when available.

![Diagnostic log sharing options in Preview](docs/screenshots/en/log-share.png)

![Diagnostic archive preparation progress](docs/screenshots/en/log-export-progress-dialog.png)

</details>

<details>
<summary>Border colour picker</summary>

Choose a camera-border colour visually or enter its hexadecimal value. One example illustrates the shared colour picker.

![Camera border colour picker](docs/screenshots/en/border-colour-dialog.png)

</details>

## Debug screens

<details>
<summary>Signals, AVM, and direct camera access</summary>

The list of AVM modes in Preview is illustrative. Panorama support and camera channel assignments depend on the firmware.

### Signals

![Debug — Signals](docs/screenshots/en/debug-signals.png)

### AVM

![Debug — AVM](docs/screenshots/en/debug-avm.png)

### Direct camera access

![Debug — Direct camera access](docs/screenshots/en/debug-direct.png)

</details>

## Troubleshooting

| Problem | What to check |
| --- | --- |
| ADB or permissions show an error | Keep the tablet awake, verify that local ADB is enabled, accept the authorization prompt, and use Grant ADB. Check the individual permissions as well; ADB access alone is not sufficient for every feature. |
| A camera is black or does not appear | Check its enable switch, activation conditions, selected display, panorama suppression, and camera access. Note the exact time and collect logs if it repeats. |
| Nothing appears on the instrument cluster | Verify that your firmware supports cluster output and that the selected view targets it. An unavailable cluster is not automatically replaced with tablet output. |
| A learned button does nothing | Check Accessibility access, the assigned gesture, and the feature's conditions. Not every firmware exposes every physical key. |
| No AVAS sound or microphone speech | Check feature/output switches, selected file or engine pack, volume, permissions, and the displayed status. Test while parked at low volume; interior audition and exterior playback use different routes. |
| Weather is missing or the city name differs | Check location permission, network access, and refresh status. Naming comes from the system geocoder, not a built-in list of translated cities. |
| Logs take a long time to export | Check the displayed phase and free space. Large continuous logs can require substantial time and temporary storage; use Cancel if needed. |

### Report a problem

1. If possible, enable **Settings → Logs → Record logcat** before reproducing the issue. Check the recording status, reproduce the problem, then stop recording.
2. Use **Share** to send logs with a comment describing what happened and when, or save the ZIP. For a new model or firmware, use **Export configuration** and transfer the package privately. It can include OEM APKs, libraries and personal data.
3. Open a [GitHub issue](https://github.com/sunlixWhyNotAvailable/byd-turnsignal-cameraview/issues). Include the app version, vehicle/model year, firmware version, approximate local time, reproduction steps, and expected versus actual behaviour.

For camera issues, include the output display and relevant preset/settings. For audio issues, state whether the route was interior or exterior and whether it was the first playback after vehicle sleep. Avoid clearing logs before collecting the evidence.

## Building from source

Use JDK 17 and the Android SDK required by the Gradle project. Distribution builds use the non-debuggable `performance` variant without minification, obfuscation, or resource shrinking.

`gradle/gradle-daemon-jvm.properties` selects Java 17 for the Gradle daemon in both Android Studio and the command line. Install JDK 17 locally; the current Gradle 8.9 wrapper does not download a missing daemon JDK automatically.

```sh
./gradlew :app:assemblePerformance
```

On Windows, use `.\gradlew.bat :app:assemblePerformance`. The APK is copied to `build_output/byd-extend-v<version>.apk`.

The embedded camera tunnels also require Windows PowerShell on Windows or PowerShell 7
(`pwsh`) on Linux, Go **1.26.10**, and Android NDK **30.0.15729638-beta2**
(SDK directory `ndk/30.0.15729638`). Go must be on `PATH`; Windows also supports the
existing `../.build-tunnel-native/go/bin/go.exe` fallback. Gradle builds for
`arm64-v8a` by default, with `-PtargetAbis=...` selecting other ABIs. Native outputs go to
`app/build/generated/tunnelJniLibs`;
the first build downloads the Go dependencies. See the [native build notes](app/src/main/native/tunnel/README.md).

The current build script uses the existing `debug` signing configuration for update continuity; its name does not make this variant debuggable. A local build can update an installed copy only if its signing certificate matches. Do not confuse the source version with a published release.

## Support the project

Donations voluntarily support the development and improvement of BYD Extend and apps for BYD cars.

**Jar card number — primary donation method:**

```text
4874 1000 3354 3078
```

Copy this number and use your bank's card-to-card transfer feature. You do not need the mono app for this method; availability, limits, and fees depend on your bank or transfer provider. Check the recipient details before confirming.

<details>
<summary>Alternative: monobank Jar link and QR code</summary>

[Open the donation Jar](https://send.monobank.ua/jar/bKFV15i9e), or scan the QR code:

[![QR code for the Support BYD app donation Jar](docs/images/support-qr.png)](https://send.monobank.ua/jar/bKFV15i9e)

</details>

**PayPal:**

```text
opriva1@gmail.com
```

In PayPal, choose Send, paste this email as the recipient and enter the amount.

The same details are available under `Project and support` beside the app title. Donations are optional; the app never makes a payment automatically.

## License

BYD Extend is licensed under the [GNU Affero General Public License v3.0 only](LICENSE). It is an independent project, not affiliated with or endorsed by BYD or the services mentioned here. Trademarks belong to their respective owners.

Generative AI tools are used for development, testing, diagnostic analysis, and documentation.

Use the app at your own risk. Camera images and telemetry can be incomplete, delayed, or unavailable. Keep the vehicle's stock safety systems in use and install, configure, and troubleshoot only while parked.
