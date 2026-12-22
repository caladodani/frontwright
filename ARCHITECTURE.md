# Frontwright — Architecture

Frontwright is an original grand-strategy engine for Android (with a desktop build for fast iteration).
At runtime it reads Clausewitz-style script data (Hearts of Iron IV format) **that the user already owns**.
No game file is ever part of this repository, its assets, or the APK.

## Modules

| Module    | Tech                                  | Purpose |
|-----------|---------------------------------------|---------|
| `core`    | Kotlin/JVM 17, LibGDX `gdx` (api)     | All engine logic and rendering: data root, script parser, game state, map, UI screens. Platform-neutral; unit-tested on the JVM. |
| `desktop` | Kotlin/JVM, LibGDX LWJGL3 backend     | `DesktopLauncher.kt`, a 1280x720 window for quick testing against the local install. |
| `android` | Android app (AGP 8.13), LibGDX Android backend | `AndroidLauncher` (landscape, immersive), with LibGDX natives for `arm64-v8a`, `armeabi-v7a` and `x86_64`. |

Package root: `io.cwmobile`. The Android applicationId is `io.cwmobile` and the namespace is `io.cwmobile.android`.

Toolchain:
- Gradle 8.14.3 (wrapper)
- Kotlin 2.1.21
- LibGDX 1.13.1
- Android: minSdk 26, compileSdk 36.1 (`compileSdk = 36` + `compileSdkMinor = 1`), targetSdk 36

LibGDX `.so` files are unpacked from the `natives` configuration into `android/build/gdx-natives/<abi>/` by the `copyAndroidNatives` task. That directory is used as the jniLibs source.

## Runtime data-root rule (hard rule)

The engine loads all game content at runtime from a configurable **data root**, represented by `io.cwmobile.data.DataRoot`:

| Platform | Data root |
|---|---|
| Desktop | First program argument, or the system property `cw.dataRoot`. Example: `./gradlew :desktop:run -Pcw.dataRoot="/path/to/Hearts of Iron IV"` |
| Android | `Context.getExternalFilesDir(null)/gamedata`, which is `/sdcard/Android/data/io.cwmobile/files/gamedata`. The user pushes their own files there, e.g. `adb push common history map localisation /sdcard/Android/data/io.cwmobile/files/gamedata/`. No storage permission is needed. |
| Unit tests | The `core` tests receive `cw.dataRoot`, set with `-Pcw.dataRoot=...` or the `CW_DATA_ROOT` environment variable. Tests that need data must **skip** (JUnit `assumeTrue`), not fail, when the data is absent. |

A root is valid when `common/`, `history/`, `map/` and `localisation/` exist. When the root is invalid, the app shows a diagnostic and does not crash.

Prohibited:
- Copying or embedding game files into `android/assets`, resources or the repo (the `.gitignore` also guards `*.dds`, `*.bmp`, `hoi4/`, `data/`).
- Using game sprites, logos or names in the app name or icon. UI art is generated shapes and colours, the LibGDX built-in font, and code-built skins.

## UI and gameplay (io.cwmobile.ui, io.cwmobile.game)

- `CwMobileGame` (App.kt) is a libgdx `Game` that owns `GameData`, `MapModel`, the shared `MapView`, the code-built `UiKit` skin and the save file.
- Screens: `LoadingScreen` (data check + progress) -> `SelectScreen` (bookmark + searchable country list) -> `GameScreen` (map, date/speed bar, state/country info panel) <-> `FocusScreen` (pan/zoom focus tree).
- `game.GameSession` holds date, speed, political power and focus progress; `FocusLayout` resolves positions, edges, exclusive pairs and focus status; `SaveData` is the JSON save (`cwmobile_save.json` in the app-local storage).
- Debug properties (desktop): cw.country, cw.screen (select|game|focus), cw.pickX/pickY, cw.panel=country, cw.autoFocus=true, cw.speed, cw.screenshot, cw.screenshotFrames.

## Asset pipeline (`io.cwmobile.gfx`)

All art is read from the data root at runtime and never stored in the repo. `GfxAssets` bundles: `DdsFile` (DXT1/3/5, raw RGB(A)/luminance, mips) and `TgaDecoder` (CPU decode); `TextureManager` (async decode, GL upload in `pump()`, LRU with byte budget, S3TC compressed upload when `GL_EXT_texture_compression_s3tc` exists, else CPU decode, checker placeholder for missing files); `GfxDatabase` (spriteType, frameAnimated, corneredTile, progressbar, maskedShield, textSprite, plus `bitmapfont` definitions from interface/*.gfx); `SpriteRenderer` (frames, 9-slice with tiling, progress, flag-in-shield compositing); `FontRegistry` (BMFont text .fnt + DDS/TGA pages merged into libGDX `BitmapFont`); `FlagProvider`. The "Asset gallery (debug)" button on the country select screen shows it all. Debug launch extras on Android: `--es screen gallery --ez cpu true --ef scroll N`.

## War, peace and diplomacy (io.cwmobile.fx, io.cwmobile.military)

- `military.WarListener` is the only thing the war simulation knows about the script world: `warStarted`, `joined`, `warEnded`, `capitulated` (true = a peace conference decides the land), and the war score of a captured province or destroyed strength. `fx.FxWar` implements it and `FxWorld.bindSim(sim)` installs it (also the access check and the automatic helpers: overlord and subjects). With no listener the simulation annexes a capitulated country as before (many tests rely on that).
- `fx.WorldTension` (sources in percent points, decay, the join limit of an ideology), `fx.Opinions` (stored modifiers plus states of the world), `fx.PeaceConferences` with `PeaceRules` (the scripted cost modifiers and AI desires of common/peace_conference) and `fx.DiplomacyAi` hang off `FxWorld`/`Diplomacy`; their state is saved inside the `dip` JSON of `FxSave`, the war contribution inside `WarSaveState.contribution`.
- Windows: `gui.PeaceConferencePanel` (interface/peaceconferencewindow.gui), `gui.WorldTensionPanel`, the diplomacy panel, `ui.OfferDialog` (code-built) are opened and paused by `GameScreen.pollPeaceAndOffers`.
- Speed rules of the war step: `WarSim.stampOf(tag)` (per-country change stamps), `ProvinceGraph.findLandPath` on flat tables, front slices in `ArmyController.frontSlice`, `WarSim.frameBudgetNanos`/`advance` returning the covered days, supply blocks, `GameSession.update` running the parts of a day under a frame budget. Tests: `WarSpeedTest`, `WarPerfTest` (`CW_PERF_DAYS`, `CW_JFR`).

## Land systems (`io.cwmobile.military`)

`MilitaryWorld.land` (a `LandSystems`, null in tests that do not need it) is asked for every division's stats (`statsOf(division)`, cached on the division until a technology, doctrine, idea, loadout or template changes) and combat bonuses (`bonusOf`). It owns the per-country state (army experience, doctrine, commanders, designer changes) and reads technologies and ideas through providers the app sets (`researchedOf` from the economy, `ideaMods` and `triggerOk` from the script world). `LandDefs` / `DoctrineDefs` / `CommanderDefs` / `LandDefines` are the static data loaded once per data root. `DivisionDesigner` holds the template editing rules, `LandSave` the save format. UI: `gui/DivisionPanel` (designer), `gui/CommandersPanel`, `gui/DoctrinePanel`, all built from the game's own `.gui` files. Many rules are simplified compared with the original game.

## Air depth and intelligence (`io.cwmobile.air`, `io.cwmobile.intel`)

`air.PlaneDefs` / `PlaneStatSet` resolve aircraft designs from the plane module files (slots, equipment types, per-mission stats) on top of `navalair.EquipmentCatalog`; `air.PlaneDesigns` keeps the designs of every country (history variants by date, designs made in the designer or by the AI) and gives production an equipment id per design (`EconomyDefs.runtimeEquipment` / `runtimeDesigns` / `hideEquipment`, wired by `air.AirWiring`). `air.AirWar` is the daily air step called from `NavalAirWorld.airDaily` (reinforcement from the stockpile, weather, interception and superiority, strategic bombing into `economy.BuildingDamage`, port strikes, recon, paradrops); `air.AirAi` makes designs, production lines and wings for AI countries; `air.WeatherSystem` reads the strategic region weather and the static weather modifiers. `intel.IntelWorld` (radar, recon, country intel levels) feeds `UnitLayer`'s fog of war (stacks hidden, `?`, estimated, exact) and `navalair.Spotting`. `gui.PlaneDesignerPanel` is the game's own `plane_designer_view.gui`; the Air panel (`ui.NavalAirUi`) has Wings / Stock / Intel / Ops tabs and the Air/Sea map mode has superiority, intel and weather views (`map.NavalAirLayer.AirView`). All state is in the navy and air save JSON.

## Game flow (`io.cwmobile.flow`, `game/SaveSlots.kt`, `ui/FlowUi.kt`)

`GameSession.flow` (a `FlowState`) holds the message log, the monthly ledger history, the war history and the game-end flags; `FlowSave` writes them into the save file next to `fx` and `military`. `SaveSlots` owns the slot files (`SlotIO` keeps it free of the file system; `FileSlotIO` writes atomically) and `SaveData.fromJsonReport` reads every section on its own so a damaged part is dropped alone. `AlertRules.evaluate(AlertFacts)` is pure; `AlertCollector` fills the facts from the live simulation (decision scan sliced over frames), `ui.AlertController` runs it every two game days and feeds `gui.AlertsBar`, which builds the icons from `interface/alerts.gui`. `FlowUi` is the one object the game screen talks to for the save browser, the log, the ledger and the game-end windows (all `ModalWindow`s on the screen's stage) and does the once-a-day bookkeeping (war history, ledger sample, end rules). `SwitchCountry.relabel` re-labels a save so the same world continues as another country; `App.openSave` opens any save as a new game screen and asks the unit layer to rebuild its player-bound world (`UnitLayer.start(force)`).
