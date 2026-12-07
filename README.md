# GridDeck (网格中枢) for GT New Horizons 2.9.0

Clean, lightweight, zero-Mixin WebAE console and monitoring suite designed specifically for **GT New Horizons 2.9.0** (Minecraft 1.7.10, AE2 `rv3-beta-1095-GTNH`).

## Phase 1 Features (v0.1.0)
- **Plug-and-Play AE Network Hub (`AE 网络中枢`)**: Place adjacent to any AE2 cable or controller—no manual coordinates or binding tools needed.
- **Bundled WebAE Console**: Single JAR (< 1 MB), embedded JDK HTTP server, zero external CDN dependencies.
- **Live AE2 Overview**: Network status, AE power usage/storage, item & fluid cell byte/type usage, and crafting CPU overview.
- **Storage & Pattern Explorer**: Instant search (Chinese/English/Mod/ID), item/fluid/craftable filters, sorting, and pagination.
- **Remote Crafting & CPU Control**: Real AE2 crafting simulation (shows required bytes, stored vs. to-craft vs. missing breakdown, and compatible CPUs), one-click submission, pause/resume, and job cancellation.
- **Flexible Auth**: Seamless localhost access (`127.0.0.1:8090`) for singleplayer testing; `/gd code` (6-digit one-time code) and `/gd passwd <password>` (PBKDF2-HMAC-SHA256) ready for public Pterodactyl server ports.
