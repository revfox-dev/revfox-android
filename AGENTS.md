# Documentation

This SDK is documented on the RevFox docs site, in the sibling `../revfox-landing` checkout: `docs-android.html`, published at https://revfox.dev/docs-android.html. The README covers the same ground in brief.

When you change the public API in `revfox/src/main/kotlin/com/revfox`, or how the SDK behaves (configuration, defaults, purchase flow, identity, restore, attributes, errors, privacy), update `docs-android.html` and the README in the same change. If the change alters what the SDK sends to the backend, also update `docs-sdk-protocol.html` there and `docs/sdk-events/README.md` in `../revfox`.

Document what the code does now, checked against the code. The site's own rules are in `../revfox-landing/AGENTS.md`.
