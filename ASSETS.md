# Brand & Visual Assets Notice

The source code of **Bako** is licensed under the [PolyForm Noncommercial License 1.0.0](LICENSE)
(with upstream open-source components governed by their respective licenses in
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)).

However, the following brand names, marks, and visual assets are **excluded from the code license**
and remain **Copyright (c) 2026 Tiggy-Chan. All rights reserved.**:

| Asset | Locations |
| :--- | :--- |
| **Bako** name and legacy **Omni Pocket** brand name | Repository metadata, app display names, store listings |
| **Bako Logo & Emblem** (transparent ice crystal with a blue orb) | `docs/assets/logo.svg`, `docs/assets/logo-dark.svg`, `docs/assets/logo-mark.svg`, `docs/assets/logo.png`, `docs/assets/logo-dark.png` |
| **Bako-chan Official Mascot & Sprites** (full-body portrait + 6-state chibi sprites + seasonal outfits) | `app/src/main/assets/pets/bako-chan/`, `app/src/main/assets/pets/bako-christmas-santa/`, `app/src/main/assets/pets/bako-christmas-elf/`, `app/src/main/assets/pets/bako-christmas-snow/` (`portrait.webp`, `idle.webp`, `thinking.webp`, `working.webp`, `happy.webp`, `approval.webp`, `sleepy.webp`, `pet.json`), plus launcher/splash branding assets `app/src/main/res/drawable-nodpi/bako_splash_fullbody.webp`, `bako_logo_avatar.webp`, and `ic_bako_logo_fg.webp` |
| **Showcase Media & Community QR Assets** | `docs/assets/showcase/*`, `docs/assets/community-qr.jpg` |

## Bako branding

On Android, Bako-chan herself serves directly as the app launcher icon (headshot) and launch splash character (static full-body portrait, defaulting to the Red Santa outfit in 0.2.10). Preserve the ice-cube emblem assets under `docs/assets/` where still referenced externally.

## Community Flavor Non-Commercial Character Packs

Curated community AI-girl companion packs under `app/src/community/assets/pets/` are **strictly non-commercial**, bundled **only** in the `community` distribution flavor (physically excluded from `playStore`), and remain copyrighted by their respective original artists with required attribution listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and each pack's `pet.json`.

## Permitted Use of Assets

- You may keep these assets intact when compiling, testing, or running unmodified copies of this
  repository for personal noncommercial use, or when reviewing and quoting the repository.
- If you redistribute a modified or derivative build under the terms of [LICENSE](LICENSE), you
  must **replace the Bako name, logo, launcher icons, and showcase assets** with your own so your
  build is not confused with an official Bako release.
- Any commercial use of the Bako name, logo, or visual assets requires prior written permission
  from the copyright holder (`Tiggy-Chan`).
