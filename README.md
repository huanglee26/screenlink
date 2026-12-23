# ScreenLink

Low-latency screen sharing from an Android phone to any browser, over the internet. Nothing to install for viewers.

- `android/` the app that shares the screen (Kotlin, WebRTC)
- `server/` the Cloudflare Worker that introduces the two devices, and the viewer page

Video goes directly between the devices when the networks allow it, otherwise through an encrypted relay.
The phone's owner approves each viewer.

## Setup

Add these under **Settings > Secrets and variables > Actions > Secrets**:

| Secret | What it is |
| --- | --- |
| `CLOUDFLARE_API_TOKEN` | API token made from the "Edit Cloudflare Workers" template |
| `CLOUDFLARE_ACCOUNT_ID` | Account ID from the Workers page |
| `HOST_KEY` | A long random password you make up (12+ characters). Type the same one into the app. |
| `TURN_HOST`, `TURN_USERNAME`, `TURN_PASSWORD` | Relay login from any TURN provider, such as ExpressTURN. Optional, but some networks need a relay. |
| `TURN_KEY_ID`, `TURN_KEY_API_TOKEN` | Used instead if you prefer Cloudflare's relay. From a Cloudflare Realtime TURN key. Optional, but some networks won't connect without it. |

Then run **Actions > Deploy server**. The run's summary shows the server address to type into the app.
The APK is attached to each **Build Android app** run.

## Test the server

`cd server && npm ci && npm test` (needs Chrome)

## Planned: remote controllers

Viewers send their gamepad over a WebRTC data channel, and the phone presents each one as a separate
virtual controller to any game (UHID/uinput through Shizuku, no root).
