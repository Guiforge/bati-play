# bati-play

Google Play services module for Bati: billing and in-app review. Not part of the F-Droid build.

It is an [Expo module](https://docs.expo.dev/modules/overview/) in Kotlin, Android only, named
`BatiPlay`. It wraps the Play Billing Library and the Play In-App Review library behind five calls
(`queryPurchases`, `queryProductDetails`, `launchPurchase`, `acknowledge`, `requestReview`). It
knows no product id and no price: the app passes the ids, and the store answers with its own
prices. One-time products only, no subscription. The app reaches it by name and treats its absence as normal.

`launchPurchase` answers true for a purchase that went through and for a pending one. Never
unlock from that answer: read the entitlement from `queryPurchases`, which marks a pending
purchase with `pending: true`. Billing errors carry the response code in their code (`E_PLAY_BILLING_ITEM_ALREADY_OWNED`),
and a second `launchPurchase` while one is open throws `E_PLAY_PURCHASE_IN_FLIGHT`.

## Why a separate repository

[Guiforge/bati](https://github.com/Guiforge/bati) is built from source by F-Droid, which refuses
Google libraries. So the code that needs them lives here, and the app's Play build workflow clones
this repository at a pinned commit into `modules/bati-play` before building. The F-Droid and
GitHub builds never clone it: the F-Droid source tree holds no Google dependency, and its
recipe needs no step to remove one.

## Local development

From a checkout of Guiforge/bati:

```bash
git clone https://github.com/Guiforge/bati-play modules/bati-play
```

`modules/bati-play/` is git-ignored there. Build the Play variant with
`EXPO_PUBLIC_DISTRIBUTION=play`, as `docs/play-module.md` in Guiforge/bati describes.

To change the module: commit here, merge, and bump `PLAY_MODULE_REF` in Guiforge/bati's
`release.yml` to the new commit.

## Checks

`./scripts/ktlint.sh`, `./scripts/detekt.sh` and `rumdl check .` run at commit through
[prek](https://github.com/j178/prek) (`prek install`), and in CI together with gitleaks, zizmor,
actionlint and a compile of the module inside a checkout of Guiforge/bati.

## Licence

MIT, see [LICENSE](LICENSE). The name and icon of Bati are not part of that grant, see
[TRADEMARKS.md](TRADEMARKS.md).
