# Changelog

Short, human-readable release notes for Swonal UI. Each version section below is automatically published to GitHub Releases and displayed inside the Android Kiosk **App Update** dialog.

## [2.65.0](https://github.com/brombomb/swonal-ui/compare/v2.64.0...v2.65.0) (2027-01-01)


### New Features

* **kiosk:** a layout made for a newer swonal opens, with a warning ([#502](https://github.com/brombomb/swonal-ui/issues/502)) ([d2d8adf](https://github.com/brombomb/swonal-ui/commit/d2d8adf3c1fc5e77124a21b0a571a78c481b57ab))

## [2.64.0](https://github.com/brombomb/swonal-ui/compare/v2.63.0...v2.64.0) (2026-12-31)


### New Features

* **kiosk:** layouts 5: panels, a button that opens widgets on a card ([#493](https://github.com/brombomb/swonal-ui/issues/493)) ([385165c](https://github.com/brombomb/swonal-ui/commit/385165cd9a1fbe5143599ff1016177da1d32766c))

## [2.63.0](https://github.com/brombomb/swonal-ui/compare/v2.62.0...v2.63.0) (2026-12-31)


### New Features

* **kiosk:** layouts 4/4: choose the workout screen layout (Standard or Flow) ([#483](https://github.com/brombomb/swonal-ui/issues/483)) ([f5e353b](https://github.com/brombomb/swonal-ui/commit/f5e353bd29b791561358bf4da46d6192aacf4e14))

## [2.62.0](https://github.com/brombomb/swonal-ui/compare/v2.61.0...v2.62.0) (2026-12-31)


### New Features

* **kiosk:** layouts 3/4: build the workout screen from single widgets ([#482](https://github.com/brombomb/swonal-ui/issues/482)) ([bb804e1](https://github.com/brombomb/swonal-ui/commit/bb804e1cb724980727a68e8006aaca48ee5860d7))

## [2.61.0](https://github.com/brombomb/swonal-ui/compare/v2.60.0...v2.61.0) (2026-12-31)


### New Features

* run each set of a one-side move as Side 1, then Side 2 ([#469](https://github.com/brombomb/swonal-ui/issues/469)) ([1aca82d](https://github.com/brombomb/swonal-ui/commit/1aca82d123ce31d53870dfc99490f6171e01d502))

## [2.60.0](https://github.com/brombomb/swonal-ui/compare/v2.59.0...v2.60.0) (2026-12-31)


### New Features

* **kiosk:** layouts 1/4: layout file format, widget list and checker ([#480](https://github.com/brombomb/swonal-ui/issues/480)) ([65a5d84](https://github.com/brombomb/swonal-ui/commit/65a5d84a83ef065805ef1499a3bd1eafff70f44c))
* **kiosk:** layouts 2/4: arrange the workout screen from standard.json ([#481](https://github.com/brombomb/swonal-ui/issues/481)) ([e478ca4](https://github.com/brombomb/swonal-ui/commit/e478ca47d3328ba203acb8e28a9b2c8849471b38))


### Bug Fixes

* **daemon:** rotate daemon.log on a Python without os.link ([#489](https://github.com/brombomb/swonal-ui/issues/489)) ([265e9f3](https://github.com/brombomb/swonal-ui/commit/265e9f3a1e0742fa1f9f90164ecd47cb0e4fa76c))
* **kiosk:** keep the display on under full-screen pages, so it can't time out and cut the motor link ([#479](https://github.com/brombomb/swonal-ui/issues/479)) ([6178afd](https://github.com/brombomb/swonal-ui/commit/6178afd30cadcb1f939c946aec6c187e3c1a8d07))

## [2.59.0](https://github.com/brombomb/swonal-ui/compare/v2.58.0...v2.59.0) (2026-12-30)


### New Features

* **daemon:** supervisor turns resistance off the moment the daemon dies ([#464](https://github.com/brombomb/swonal-ui/issues/464)) ([36a4f05](https://github.com/brombomb/swonal-ui/commit/36a4f05aaf30d0ea2a0bc17a68e468c50dc09229))
* **kiosk,server-app:** a Free Lift set keeps counting until it is logged ([#477](https://github.com/brombomb/swonal-ui/issues/477)) ([061f9b9](https://github.com/brombomb/swonal-ui/commit/061f9b9fadf18842a8a329d48f062aba673e66a1))


### Bug Fixes

* **kiosk:** count negative spotted weight as assist, so V1 Burnout reps show apart ([#467](https://github.com/brombomb/swonal-ui/issues/467)) ([123c468](https://github.com/brombomb/swonal-ui/commit/123c468f0f1de3169f28d2d58f7ffd37abcd1a88))

## [2.58.0](https://github.com/brombomb/swonal-ui/compare/v2.57.0...v2.58.0) (2026-12-30)


### New Features

* sync Workout Screen settings with the profile and edit them from the Companion ([#461](https://github.com/brombomb/swonal-ui/issues/461)) ([9d1a0cc](https://github.com/brombomb/swonal-ui/commit/9d1a0cc4fc4bb44133ce7c51d09db7a36d922215))


### Bug Fixes

* remove a lifter's routines and friends with the lifter ([#460](https://github.com/brombomb/swonal-ui/issues/460)) ([01b79b8](https://github.com/brombomb/swonal-ui/commit/01b79b8aa0a48a3f413b680d0dc695ebe32f74a5))

## [2.57.0](https://github.com/brombomb/swonal-ui/compare/v2.56.0...v2.57.0) (2026-12-30)


### New Features

* **kiosk:** routine progress card on the workout screen ([#463](https://github.com/brombomb/swonal-ui/issues/463)) ([698a49f](https://github.com/brombomb/swonal-ui/commit/698a49f9a01dba9ff7ea8b6a370fc7ca53db2d75))
* **server-app:** delete a training program from the Companion ([#452](https://github.com/brombomb/swonal-ui/issues/452)) ([3d9b7c7](https://github.com/brombomb/swonal-ui/commit/3d9b7c7fbb9fbd626ffbc48df0e8a9e232e8abdc))
* **server-app:** warn when kiosk sync or backups have stopped ([#462](https://github.com/brombomb/swonal-ui/issues/462)) ([b4e6f1f](https://github.com/brombomb/swonal-ui/commit/b4e6f1f2d732339f593bca66e0defc189627d260))


### Bug Fixes

* demo video changes from the phone reach the kiosk, for the right lifter ([#459](https://github.com/brombomb/swonal-ui/issues/459)) ([80a67ee](https://github.com/brombomb/swonal-ui/commit/80a67eed7b417227bf2d1eff9291b7953aaac9e7))

## [2.56.0](https://github.com/brombomb/swonal-ui/compare/v2.55.1...v2.56.0) (2026-12-30)


### New Features

* **kiosk,server-app:** keep counting when you turn the weight off mid-set ([#453](https://github.com/brombomb/swonal-ui/issues/453)) ([856dd61](https://github.com/brombomb/swonal-ui/commit/856dd616ee3279cb845cba88afff6a6ae6a8864e))


### Bug Fixes

* remove continuous adbd watchdog loop breaking Stock handoff + multi-agent safety & security hardening ([#456](https://github.com/brombomb/swonal-ui/issues/456)) ([1eccf47](https://github.com/brombomb/swonal-ui/commit/1eccf47706dbd2760153241484e836aa69123e22))

## [2.55.1](https://github.com/brombomb/swonal-ui/compare/v2.55.0...v2.55.1) (2026-12-29)


### Bug Fixes

* **daemon:** don't count the board's start-point jump as movement for the inactivity cutoff ([#414](https://github.com/brombomb/swonal-ui/issues/414)) ([43c6e01](https://github.com/brombomb/swonal-ui/commit/43c6e016e9c712c7ab0b485ad007fdd994bcfd69))
* **server-app:** make the web app usable on a phone ([#465](https://github.com/brombomb/swonal-ui/issues/465)) ([c2dd01c](https://github.com/brombomb/swonal-ui/commit/c2dd01cc27ae8a4a5451d4e68f360ad0c07d08e1))

## [2.55.0](https://github.com/brombomb/swonal-ui/compare/v2.54.0...v2.55.0) (2026-12-26)


### New Features

* **mcp:** browse and manage training programs with server sync ([#373](https://github.com/brombomb/swonal-ui/issues/373)) ([04f7a0d](https://github.com/brombomb/swonal-ui/commit/04f7a0d457ad5226cc3a1270ea5f53ef1505af78))

## [2.54.0](https://github.com/brombomb/swonal-ui/compare/v2.53.0...v2.54.0) (2026-12-26)


### New Features

* **kiosk:** add App Settings icons, 3-column Exercise Catalog tab, Stock toggle rename, and Diagnostics cleanup ([#332](https://github.com/brombomb/swonal-ui/issues/332)) ([3634e5b](https://github.com/brombomb/swonal-ui/commit/3634e5b3a389aeb5e413ea3f07322ee2d7995b3d))
* **kiosk:** Keep Weight Changes, carry a hand-set weight to an exercise's other sets and side ([#444](https://github.com/brombomb/swonal-ui/issues/444)) ([8c74ab0](https://github.com/brombomb/swonal-ui/commit/8c74ab0eb3d8d7e6ef054e3e107a84aab55fc037))
* **media:** import standalone exercise video packs ([#397](https://github.com/brombomb/swonal-ui/issues/397)) ([59b106c](https://github.com/brombomb/swonal-ui/commit/59b106ccaf7ee63790f3410fd6b92060e3cf6cb3))
* **server-app,kiosk:** sync exercise form media from Server to Kiosk ([#349](https://github.com/brombomb/swonal-ui/issues/349)) ([a23310e](https://github.com/brombomb/swonal-ui/commit/a23310e17e9cf08df34e220eb2600571d6b67205))
* **server-app:** theme MCP tools for agents ([#370](https://github.com/brombomb/swonal-ui/issues/370)) ([13dc7ce](https://github.com/brombomb/swonal-ui/commit/13dc7cedf2d76012a8b7bede484076054d3ebc09))

## [2.53.0](https://github.com/brombomb/swonal-ui/compare/v2.52.2...v2.53.0) (2026-12-26)


### New Features

* **server-app:** group the web kiosk like the machine's workout screen ([#446](https://github.com/brombomb/swonal-ui/issues/446)) ([f6de6a6](https://github.com/brombomb/swonal-ui/commit/f6de6a612bb8d6ea3e77875e2d79ceb5e49c6dad))


### Bug Fixes

* **daemon,kiosk,server-app:** off-Tonal follow-up: hold a press mid-engage and inside the debounce window ([#435](https://github.com/brombomb/swonal-ui/issues/435)) ([6d01128](https://github.com/brombomb/swonal-ui/commit/6d011289be9bb2923f97b5c5ea3689dec70bb7cf))
* **kiosk:** stop the program strip flickering and squeezing the dial as the cables move ([#447](https://github.com/brombomb/swonal-ui/issues/447)) ([98c0620](https://github.com/brombomb/swonal-ui/commit/98c0620e5663a5a9cba951ea13dd0a8d79163037))

## [2.52.2](https://github.com/brombomb/swonal-ui/compare/v2.52.1...v2.52.2) (2026-12-24)


### Bug Fixes

* **kiosk,server-app:** don't show an off-Tonal barbell move at twice its weight ([#437](https://github.com/brombomb/swonal-ui/issues/437)) ([41b5106](https://github.com/brombomb/swonal-ui/commit/41b51063e114651ff45ecfc03500926be4cab562))

## [2.52.1](https://github.com/brombomb/swonal-ui/compare/v2.52.0...v2.52.1) (2026-12-24)


### Bug Fixes

* **kiosk:** retry HR notification-enable on Android 6 (Garmin Venu status 14) ([#440](https://github.com/brombomb/swonal-ui/issues/440)) ([044ce81](https://github.com/brombomb/swonal-ui/commit/044ce81c82a3fea26184110fe5ac341aa9893a8a))

## [2.52.0](https://github.com/brombomb/swonal-ui/compare/v2.51.0...v2.52.0) (2026-12-23)


### New Features

* **kiosk,server-app:** show Smart Bar weights as the bar total and send half to the motor, like stock Tonal ([#380](https://github.com/brombomb/swonal-ui/issues/380)) ([035a50d](https://github.com/brombomb/swonal-ui/commit/035a50dcec7c14c1c8fa9f685d1150d3edce86a9))

## [2.51.0](https://github.com/brombomb/swonal-ui/compare/v2.50.0...v2.51.0) (2026-12-23)


### New Features

* off-Tonal moves never load the cables, and log the weight you used ([#339](https://github.com/brombomb/swonal-ui/issues/339)) ([f1f5e4e](https://github.com/brombomb/swonal-ui/commit/f1f5e4e675c3fc41ce1adafb4ecd3bc8e2662931))

## [2.50.0](https://github.com/brombomb/swonal-ui/compare/v2.49.1...v2.50.0) (2026-12-23)


### New Features

* **companion:** import catalogs, choose programs and start standalone workouts ([#374](https://github.com/brombomb/swonal-ui/issues/374)) ([9faff76](https://github.com/brombomb/swonal-ui/commit/9faff76f3c4d0fb36840d74c3d40f552116e283a))

## [2.49.1](https://github.com/brombomb/swonal-ui/compare/v2.49.0...v2.49.1) (2026-12-23)


### Bug Fixes

* **daemon,kiosk:** leave the board's own cable speed alone, relay start_point_moved ([#431](https://github.com/brombomb/swonal-ui/issues/431)) ([4f27101](https://github.com/brombomb/swonal-ui/commit/4f2710175fabfa72b33b259938963dbe5df6eaa9))

## [2.49.0](https://github.com/brombomb/swonal-ui/compare/v2.48.0...v2.49.0) (2026-12-23)


### New Features

* **daemon,kiosk:** say when the motor board moves the load's start point ([#413](https://github.com/brombomb/swonal-ui/issues/413)) ([8fdb4d8](https://github.com/brombomb/swonal-ui/commit/8fdb4d88b183169f6e2ad1fa3d9511233ffcdf68))
* **kiosk,server-app:** quick weights on the weight keypad by machine ([#426](https://github.com/brombomb/swonal-ui/issues/426)) ([03c2add](https://github.com/brombomb/swonal-ui/commit/03c2add61363ae8cfeb5dce7368b43799e647524))

## [2.48.0](https://github.com/brombomb/swonal-ui/compare/v2.47.1...v2.48.0) (2026-12-23)


### New Features

* **kiosk:** delete a training program ([#415](https://github.com/brombomb/swonal-ui/issues/415)) ([ece76bf](https://github.com/brombomb/swonal-ui/commit/ece76bfb3e6e1b47c4ff4a9d7e0b5a9b8e11b6eb))
* **kiosk:** regroup the workout screen by task and keep the load dial clear ([#425](https://github.com/brombomb/swonal-ui/issues/425)) ([915368c](https://github.com/brombomb/swonal-ui/commit/915368cf3266f7fd7f11c2c3201d2194b8ae8e52))

## [2.47.1](https://github.com/brombomb/swonal-ui/compare/v2.47.0...v2.47.1) (2026-12-23)


### Bug Fixes

* **daemon:** a press made while the weight is on never engages ([#419](https://github.com/brombomb/swonal-ui/issues/419)) ([6747d45](https://github.com/brombomb/swonal-ui/commit/6747d4508c846e77791adeff54827e64930f7a45))
* **daemon:** an engage waiting behind a safety cutoff is refused, not sent after it ([#423](https://github.com/brombomb/swonal-ui/issues/423)) ([9b4121e](https://github.com/brombomb/swonal-ui/commit/9b4121ec4ffdf841bcbea40af7b30d88215839b8))
* **daemon:** lock the motor port again before every open ([#416](https://github.com/brombomb/swonal-ui/issues/416)) ([84b88a4](https://github.com/brombomb/swonal-ui/commit/84b88a4a4cd6e7d42b464c8cb84fc8fab441dd1a))
* **daemon:** the profile echo leaves out the byte the board fills in ([#421](https://github.com/brombomb/swonal-ui/issues/421)) ([61b1af0](https://github.com/brombomb/swonal-ui/commit/61b1af062d39e758c69f2106b579cbde1e33f937))
* **kiosk:** a weight-off counts as done only when the daemon acknowledged it ([#420](https://github.com/brombomb/swonal-ui/issues/420)) ([43a9f4f](https://github.com/brombomb/swonal-ui/commit/43a9f4f6f110a1bd0a3471f84e5c328b85f03b74))
* **kiosk:** let a routine item with per-set targets be removed from its block ([#411](https://github.com/brombomb/swonal-ui/issues/411)) ([f105f8e](https://github.com/brombomb/swonal-ui/commit/f105f8e477f909367c571206d9f1652f07849dbd))

## [2.47.0](https://github.com/brombomb/swonal-ui/compare/v2.46.0...v2.47.0) (2026-12-22)


### New Features

* **server-app:** add JSON and SQLite backup restore endpoints ([#392](https://github.com/brombomb/swonal-ui/issues/392)) ([f349525](https://github.com/brombomb/swonal-ui/commit/f3495255b1f6ebc0e2ad91c82a687e6f91c8bfc0))

## [2.46.0](https://github.com/brombomb/swonal-ui/compare/v2.45.0...v2.46.0) (2026-12-21)


### New Features

* **kiosk:** count only full-weight reps toward the rep goal ([#312](https://github.com/brombomb/swonal-ui/issues/312)) ([4c28d9b](https://github.com/brombomb/swonal-ui/commit/4c28d9b05d5811917ea7f258387ef339dface71a))

## [2.45.0](https://github.com/brombomb/swonal-ui/compare/v2.44.0...v2.45.0) (2026-12-21)


### New Features

* **kiosk:** per-profile theme packs (colors) with built-ins and a contrast check ([#366](https://github.com/brombomb/swonal-ui/issues/366)) ([c674463](https://github.com/brombomb/swonal-ui/commit/c674463f9874ccfb5e922a5df3fb2c5e07a11aae))
* **kiosk:** show the record each PR beat and the change since last time on the workout summary ([#334](https://github.com/brombomb/swonal-ui/issues/334)) ([fc0cad6](https://github.com/brombomb/swonal-ui/commit/fc0cad619231935810d63fa4aa7a60816893d48b))

## [2.44.0](https://github.com/brombomb/swonal-ui/compare/v2.43.2...v2.44.0) (2026-12-21)


### New Features

* **kiosk:** show lighter reps in History and count them in rep totals ([#310](https://github.com/brombomb/swonal-ui/issues/310)) ([70c8685](https://github.com/brombomb/swonal-ui/commit/70c86854a36a368169635a45442a9cb53710367d))
* **kiosk:** Silent Mode, a per-lifter setting that keeps the Tonal silent ([#292](https://github.com/brombomb/swonal-ui/issues/292)) ([6170ef0](https://github.com/brombomb/swonal-ui/commit/6170ef0dccd283da4e4326be087eff839b92d8b3))

## [2.43.2](https://github.com/brombomb/swonal-ui/compare/v2.43.1...v2.43.2) (2026-12-21)


### Bug Fixes

* **kiosk,ci:** gate update prompt on swonal-kiosk-checksums.json ([#406](https://github.com/brombomb/swonal-ui/issues/406)) ([b6a4693](https://github.com/brombomb/swonal-ui/commit/b6a469315b4f62b9ffaf31ad5952057df3ed3a2e))
* **kiosk:** replace GeckoView readiness dashboard with native Kotlin view ([#402](https://github.com/brombomb/swonal-ui/issues/402)) ([e0ce6ef](https://github.com/brombomb/swonal-ui/commit/e0ce6ef5f17efdcb090e584239b6f32557023489))

## [2.43.1](https://github.com/brombomb/swonal-ui/compare/v2.43.0...v2.43.1) (2026-12-21)


### Bug Fixes

* **kiosk:** avoid adjacent '((' in relaunch command for mksh ([#404](https://github.com/brombomb/swonal-ui/issues/404)) ([a7b9be0](https://github.com/brombomb/swonal-ui/commit/a7b9be0aecd7f5b1aba5b33cef05fecd8868025e))

## [2.43.0](https://github.com/brombomb/swonal-ui/compare/v2.42.0...v2.43.0) (2026-12-21)


### New Features

* **kiosk:** schedule and track training programs on Tonal ([#364](https://github.com/brombomb/swonal-ui/issues/364)) ([7a45811](https://github.com/brombomb/swonal-ui/commit/7a45811f76a3a0b14805d3e0daee4ba85a4aef40))

## [2.42.0](https://github.com/brombomb/swonal-ui/compare/v2.41.8...v2.42.0) (2026-12-20)


### New Features

* **companion:** live rep analysis, part 1 ([#285](https://github.com/brombomb/swonal-ui/issues/285)) ([f001d8e](https://github.com/brombomb/swonal-ui/commit/f001d8e45f34907c2a571ba485bf21503308097b))
* **kiosk,server-app:** draw a fit, athletic figure on the History muscle map ([#361](https://github.com/brombomb/swonal-ui/issues/361)) ([975b86f](https://github.com/brombomb/swonal-ui/commit/975b86ff902bd677f4c6f4bb8b45836d8e0e1bb3))
* **kiosk:** show muscle readiness in History Summary ([#293](https://github.com/brombomb/swonal-ui/issues/293)) ([0a54b8a](https://github.com/brombomb/swonal-ui/commit/0a54b8ad8482d55012ce00881a7fa93ea1e3a677))


### Bug Fixes

* **mcp:** use /mcp Streamable HTTP endpoint in server UI, kiosk, and docs ([#399](https://github.com/brombomb/swonal-ui/issues/399)) ([4fcf199](https://github.com/brombomb/swonal-ui/commit/4fcf199a519aa633cb0638b5add234f3d27e3893))

## [2.41.8](https://github.com/brombomb/swonal-ui/compare/v2.41.7...v2.41.8) (2026-12-19)


### Bug Fixes

* **daemon,kiosk,server-app:** the weight is per cable; the LEFT/RIGHT panels stop showing half of it ([#389](https://github.com/brombomb/swonal-ui/issues/389)) ([44d0218](https://github.com/brombomb/swonal-ui/commit/44d02184ab4704ff67a6e356a3fb9e02d38a2fb4))
* **kiosk:** check a daemon bundle can start before swapping it in, and keep the previous one ([#250](https://github.com/brombomb/swonal-ui/issues/250)) ([ef67e48](https://github.com/brombomb/swonal-ui/commit/ef67e482700bc4eae370094175fba5736c0913a0))
* **kiosk:** hold handle-button engages for a switch's, a coach's and a refused weight ([#381](https://github.com/brombomb/swonal-ui/issues/381)) ([421537f](https://github.com/brombomb/swonal-ui/commit/421537f866264d98533b22ba1ebc828c0813e3f7))

## [2.41.7](https://github.com/brombomb/swonal-ui/compare/v2.41.6...v2.41.7) (2026-12-19)


### Bug Fixes

* cap the weight per cable at the Tonal model's own limit (100 lb Tonal 1, 125 lb Tonal 2) and say when a load is lowered ([#388](https://github.com/brombomb/swonal-ui/issues/388)) ([22aa4cb](https://github.com/brombomb/swonal-ui/commit/22aa4cb8af5e94a8c20fc0a23f871823d697e5a1))

## [2.41.6](https://github.com/brombomb/swonal-ui/compare/v2.41.5...v2.41.6) (2026-12-19)


### Bug Fixes

* **daemon:** answer every handle press during a mode switch, and write the minimum profile at the switch's start ([#390](https://github.com/brombomb/swonal-ui/issues/390)) ([d45d5ef](https://github.com/brombomb/swonal-ui/commit/d45d5ef155ce172c8fd3f68793d8f333d6ed707e))

## [2.41.5](https://github.com/brombomb/swonal-ui/compare/v2.41.4...v2.41.5) (2026-12-19)


### Bug Fixes

* **daemon:** mode-switch follow-ups to [#315](https://github.com/brombomb/swonal-ui/issues/315): confirmed Stock handoff, verdict kept through the commit, Recover Motor hold ([#385](https://github.com/brombomb/swonal-ui/issues/385)) ([559b4f4](https://github.com/brombomb/swonal-ui/commit/559b4f4d1ca2d39e23eeef198637130be10560a5))

## [2.41.4](https://github.com/brombomb/swonal-ui/compare/v2.41.3...v2.41.4) (2026-12-18)


### Bug Fixes

* **kiosk:** hold handle-button engages while the kiosk still owes the shown step's weight ([#376](https://github.com/brombomb/swonal-ui/issues/376)) ([83c43e8](https://github.com/brombomb/swonal-ui/commit/83c43e890ebed30374c6f132c7bbcd2d9c86624f))
* **kiosk:** pills, modifier and keypad go from the last weight sent; a tap during a lifter switch is dropped ([#378](https://github.com/brombomb/swonal-ui/issues/378)) ([a210fff](https://github.com/brombomb/swonal-ui/commit/a210fff5be2a2cb7d596dd949b9bb4e1b0e72c0b))

## [2.41.3](https://github.com/brombomb/swonal-ui/compare/v2.41.2...v2.41.3) (2026-12-18)


### Bug Fixes

* **daemon:** turn the weight off and hold engages for the whole mode switch ([#315](https://github.com/brombomb/swonal-ui/issues/315)) ([792967d](https://github.com/brombomb/swonal-ui/commit/792967d4806633982908f432483b48b9ca9ff073))
* **kiosk:** weight taps step from the last weight sent and say when nothing went out ([#375](https://github.com/brombomb/swonal-ui/issues/375)) ([5083468](https://github.com/brombomb/swonal-ui/commit/5083468648a13c21919def67245c921022004fe4))

## [2.41.2](https://github.com/brombomb/swonal-ui/compare/v2.41.1...v2.41.2) (2026-12-18)


### Bug Fixes

* **daemon,kiosk:** motor FAULT recovery, SerialException safety, and startup disengage retry ([#327](https://github.com/brombomb/swonal-ui/issues/327)) ([c454692](https://github.com/brombomb/swonal-ui/commit/c45469214644d6c80e129d8b90396aa167f89ec7))
* **daemon:** compare the board's profile echo with the weight sent ([#372](https://github.com/brombomb/swonal-ui/issues/372)) ([d5ac780](https://github.com/brombomb/swonal-ui/commit/d5ac7800baa9290047fd92cce585c4bbc865a3ba))

## [2.41.1](https://github.com/brombomb/swonal-ui/compare/v2.41.0...v2.41.1) (2026-12-18)


### Bug Fixes

* **server-app:** keep SWONAL_API_TOKEN as the API token after login ([#365](https://github.com/brombomb/swonal-ui/issues/365)) ([830e411](https://github.com/brombomb/swonal-ui/commit/830e41146ecca91b37b8c378dac52bbddf6b78bc))

## [2.41.0](https://github.com/brombomb/swonal-ui/compare/v2.40.0...v2.41.0) (2026-12-17)


### New Features

* **server-app:** add custom exercises from the Admin page and MCP, including off-Tonal and timed moves ([#323](https://github.com/brombomb/swonal-ui/issues/323)) ([a2570f6](https://github.com/brombomb/swonal-ui/commit/a2570f60c27ee9f3a4a8b01b146a0ce7d5ae6ad1))


### Bug Fixes

* **server-app,wear-companion:** surface daemon profile refusals in companion UIs ([#305](https://github.com/brombomb/swonal-ui/issues/305)) ([5f6cf71](https://github.com/brombomb/swonal-ui/commit/5f6cf71cd323d8e226e2cf561a7429253225ada8))
* **sync,server-app,kiosk:** push local data first on initial cloud sync and drop dummy users ([#329](https://github.com/brombomb/swonal-ui/issues/329)) ([9cda7db](https://github.com/brombomb/swonal-ui/commit/9cda7db191b1eed00e90ece4910bd05e782879d1))

## [2.40.0](https://github.com/brombomb/swonal-ui/compare/v2.39.0...v2.40.0) (2026-12-17)


### New Features

* **kiosk:** replace GeckoView Spotify login with QR code pairing and remove GeckoView ([#172](https://github.com/brombomb/swonal-ui/issues/172)) ([431584f](https://github.com/brombomb/swonal-ui/commit/431584f044b519f46ba6e7a94793db19fcc8abbe))


### Bug Fixes

* **kiosk:** weight-path fixes after the merges (First Set Only, Work-In partner AUTO hold, DECISIONS restore) ([#325](https://github.com/brombomb/swonal-ui/issues/325)) ([6c1c37d](https://github.com/brombomb/swonal-ui/commit/6c1c37dc213669b77a63f54f7607c0b6397c4010))

## [2.39.0](https://github.com/brombomb/swonal-ui/compare/v2.38.0...v2.39.0) (2026-12-17)


### New Features

* **kiosk:** turn Spotter or Burnout on alongside Eccentric, Chains or Smart Flex ([#313](https://github.com/brombomb/swonal-ui/issues/313)) ([49c0e19](https://github.com/brombomb/swonal-ui/commit/49c0e19f993aba87113953e757c74f6fb70f5d0f))


### Bug Fixes

* **wear-companion,kiosk,server-app:** fix PR 0-rep/0-lb display and guards, share user profile colors, and drop manual Kiosk/API inputs ([#346](https://github.com/brombomb/swonal-ui/issues/346)) ([c89052b](https://github.com/brombomb/swonal-ui/commit/c89052be652804e49ea8ac8d0e9a4890acdbafd1))

## [2.38.0](https://github.com/brombomb/swonal-ui/compare/v2.37.1...v2.38.0) (2026-12-17)


### New Features

* **kiosk:** add native Media3 ExoPlayer stage with pluggable MediaSource adapters ([#352](https://github.com/brombomb/swonal-ui/issues/352)) ([31d20c0](https://github.com/brombomb/swonal-ui/commit/31d20c0e2eaa97b35ff30aaad7edefdf3abffdb7))
* **server-app:** align Server Settings tabs 1:1 with Kiosk Application Settings ([#350](https://github.com/brombomb/swonal-ui/issues/350)) ([b5c174e](https://github.com/brombomb/swonal-ui/commit/b5c174e4ab0ec87c36c10a2a5eddf4cf46befa7d))
* **wear-companion:** add Swocial tab and /api/friends client to Android Mobile Companion ([#347](https://github.com/brombomb/swonal-ui/issues/347)) ([30f6716](https://github.com/brombomb/swonal-ui/commit/30f67165f425eb1d851ba9542c26e8504cc1d43c))


### Bug Fixes

* **server-app:** tighten Companion Web mobile footer height and improve Builder mobile readability ([#348](https://github.com/brombomb/swonal-ui/issues/348)) ([8e10c32](https://github.com/brombomb/swonal-ui/commit/8e10c32f2c16f106f48ee76fbd91aec1ef91cab0))
* **wear-companion:** fix Watch APK push channel close at 3% and add adaptive launcher icons ([#345](https://github.com/brombomb/swonal-ui/issues/345)) ([3ac0ceb](https://github.com/brombomb/swonal-ui/commit/3ac0ceb32e18e6b6269b9d8659cf643536dd49ab))

## [2.37.1](https://github.com/brombomb/swonal-ui/compare/v2.37.0...v2.37.1) (2026-12-16)


### Bug Fixes

* deleted workouts stay out of MCP history, records and the exercise delete guard ([#340](https://github.com/brombomb/swonal-ui/issues/340)) ([fda1ec5](https://github.com/brombomb/swonal-ui/commit/fda1ec55d2d680671afa18915f82105997c0d374))
* **kiosk:** use compact single-line lifting mode labels under weight dial to prevent UI jump ([#331](https://github.com/brombomb/swonal-ui/issues/331)) ([d996a94](https://github.com/brombomb/swonal-ui/commit/d996a945819906ca604ef3feef945465039e16fd))

## [2.37.0](https://github.com/brombomb/swonal-ui/compare/v2.36.0...v2.37.0) (2026-12-16)


### New Features

* **daemon:** report the motor board's temperatures and fan in /health (read only) ([#337](https://github.com/brombomb/swonal-ui/issues/337)) ([efdce82](https://github.com/brombomb/swonal-ui/commit/efdce8297dfb4e8d36b38d2117541467f988efea))
* **kiosk:** a clearer, livelier PR pop-up ([#336](https://github.com/brombomb/swonal-ui/issues/336)) ([c46f083](https://github.com/brombomb/swonal-ui/commit/c46f08323cf457f86f52642c8262c9cf0a47b292))
* **kiosk:** an award pop-up that shows the medal you earned ([#342](https://github.com/brombomb/swonal-ui/issues/342)) ([7169027](https://github.com/brombomb/swonal-ui/commit/7169027850b9804c0947967942c84b7abd5f7573))
* **kiosk:** new pop-up sounds, and pop-ups step aside when you lift ([#335](https://github.com/brombomb/swonal-ui/issues/335)) ([d12a09c](https://github.com/brombomb/swonal-ui/commit/d12a09cdff5e503c8e122f57da3a9d9ed4694cf4))
* **kiosk:** polish the post-workout summary ([#333](https://github.com/brombomb/swonal-ui/issues/333)) ([2aa8016](https://github.com/brombomb/swonal-ui/commit/2aa80165d805c92774775f18b412b5418d601cbb))
* **kiosk:** set an assistive mode on routine steps ([#309](https://github.com/brombomb/swonal-ui/issues/309)) ([b6141ab](https://github.com/brombomb/swonal-ui/commit/b6141ab24ea1d6363caf92656566696c2bebc0aa))
* **kiosk:** Strength chart timeframes, one dot per day and a quieter selection ([#324](https://github.com/brombomb/swonal-ui/issues/324)) ([9cdb22c](https://github.com/brombomb/swonal-ui/commit/9cdb22cb02b5a2c1389aa3386287b998746b48ec))


### Bug Fixes

* **daemon:** a second handle press while a held press confirms its disengage no longer faults ([#338](https://github.com/brombomb/swonal-ui/issues/338)) ([e8bf93f](https://github.com/brombomb/swonal-ui/commit/e8bf93f6708e22ddbd925a7e7927c1472c315b99))
* **daemon:** shield the supervisor and daemon from the low-memory killer and rotate daemon.log while the daemon runs ([#255](https://github.com/brombomb/swonal-ui/issues/255)) ([38fa895](https://github.com/brombomb/swonal-ui/commit/38fa8958083ce89b26f6f4f4b303324525b62a99))
* **kiosk,scripts:** add on-demand daemon sync, boot root retries, and Magisk SU persistence ([#328](https://github.com/brombomb/swonal-ui/issues/328)) ([eca6eda](https://github.com/brombomb/swonal-ui/commit/eca6eda5a680cfac6767da9f0ecc037491410e2d))
* **kiosk:** stage SQLite backups off FUSE, move export to Admin, and add on-device restore ([#330](https://github.com/brombomb/swonal-ui/issues/330)) ([e530983](https://github.com/brombomb/swonal-ui/commit/e530983c3b1da0b455bd100e6457fe1a62cd8abc))

## [2.36.0](https://github.com/brombomb/swonal-ui/compare/v2.35.0...v2.36.0) (2026-12-15)


### New Features

* **server-app:** Spotter or Burnout with a weight mode on the web kiosk and Companion ([#311](https://github.com/brombomb/swonal-ui/issues/311)) ([61fb393](https://github.com/brombomb/swonal-ui/commit/61fb393b1894f0baf259c77deceb734c765f1680))


### Bug Fixes

* **daemon:** write a safe profile at bring-up and check firmware on a warm restart ([#272](https://github.com/brombomb/swonal-ui/issues/272)) ([952f72f](https://github.com/brombomb/swonal-ui/commit/952f72f0778402d088125dc8270e76afccb39d26))

## [2.35.0](https://github.com/brombomb/swonal-ui/compare/v2.34.2...v2.35.0) (2026-12-15)


### New Features

* **companion:** move muscle readiness into History ([#283](https://github.com/brombomb/swonal-ui/issues/283)) ([529bc85](https://github.com/brombomb/swonal-ui/commit/529bc8588aad449a986112f3f3500ccd814e44f5))
* **daemon:** combine Spotter or Burnout with Eccentric, Chains or Smart Flex ([#306](https://github.com/brombomb/swonal-ui/issues/306)) ([c1cb7bd](https://github.com/brombomb/swonal-ui/commit/c1cb7bd638e8da2c11ceea716b28573e81d5ae8b))
* **daemon:** hold handle-button engages while an app says a step load is pending ([#238](https://github.com/brombomb/swonal-ui/issues/238)) ([6138b76](https://github.com/brombomb/swonal-ui/commit/6138b760dad3145d9868e73a870db42e7b2dcfae))
* **kiosk:** tap the speaker icon to mute, and keep the volume you set ([#291](https://github.com/brombomb/swonal-ui/issues/291)) ([00f5704](https://github.com/brombomb/swonal-ui/commit/00f5704f0918187bb014ba2ec2d83418ef919307))
* **kiosk:** understand combined Spotter/Burnout modes ([#307](https://github.com/brombomb/swonal-ui/issues/307)) ([b2f6493](https://github.com/brombomb/swonal-ui/commit/b2f6493d37438ed51f91d9a904b4345e76502799))


### Bug Fixes

* **kiosk:** leave Stock Tonal's motor service to the mode switch when re-enabling Stock Tonal ([#245](https://github.com/brombomb/swonal-ui/issues/245)) ([eecffb2](https://github.com/brombomb/swonal-ui/commit/eecffb2dde73e39fac1674e43ae41dc21e5ff2e8))
* **server-app:** send a refused step load once the weight is off in home-server mode ([#279](https://github.com/brombomb/swonal-ui/issues/279)) ([8810ee7](https://github.com/brombomb/swonal-ui/commit/8810ee7a1f923545881916319211380dd3333442))

## [2.34.2](https://github.com/brombomb/swonal-ui/compare/v2.34.1...v2.34.2) (2026-12-14)


### Bug Fixes

* **kiosk:** never load a guessed AUTO weight before the saved ones are read ([#281](https://github.com/brombomb/swonal-ui/issues/281)) ([501afad](https://github.com/brombomb/swonal-ui/commit/501afad02b351d0ff876da122de32272719cfeb9))

## [2.34.1](https://github.com/brombomb/swonal-ui/compare/v2.34.0...v2.34.1) (2026-12-14)


### Bug Fixes

* give a Work-In partner the next routine step's weight from the Companion and home server ([#273](https://github.com/brombomb/swonal-ui/issues/273)) ([1e89fa3](https://github.com/brombomb/swonal-ui/commit/1e89fa3d18a9d2b1d4bd6542cc37a43395febae5))
* **kiosk:** log the weight a set was lifted at, and base "+5" on it ([#274](https://github.com/brombomb/swonal-ui/issues/274)) ([ee6dcd1](https://github.com/brombomb/swonal-ui/commit/ee6dcd144c9ef095b35775f39aec3536ae9f4224))
* **kiosk:** remember AUTO weights for sets logged from the Companion ([#280](https://github.com/brombomb/swonal-ui/issues/280)) ([df4062a](https://github.com/brombomb/swonal-ui/commit/df4062ace05b596322cd8f6433937687afe8e1e4))
* **web:** load the routine step's weight on a Companion lifter switch ([#278](https://github.com/brombomb/swonal-ui/issues/278)) ([7a4c2a8](https://github.com/brombomb/swonal-ui/commit/7a4c2a8956252f343ae599c04758498f69befc4b))

## [2.34.0](https://github.com/brombomb/swonal-ui/compare/v2.33.0...v2.34.0) (2026-12-14)


### New Features

* **kiosk:** New high, Level up and Anniversary awards ([#289](https://github.com/brombomb/swonal-ui/issues/289)) ([5af99ae](https://github.com/brombomb/swonal-ui/commit/5af99ae6c64beba6d5a0d886e822188cab08ea75))
* **kiosk:** Strength Score over time chart ([#268](https://github.com/brombomb/swonal-ui/issues/268)) ([4f054f3](https://github.com/brombomb/swonal-ui/commit/4f054f36ae6e19bd2d828cf7f4406f885beb95b9))
* **kiosk:** what counts toward the Strength Score ([#269](https://github.com/brombomb/swonal-ui/issues/269)) ([c439ff4](https://github.com/brombomb/swonal-ui/commit/c439ff4ce9b24e012624ab0cf94811998bda9490))


### Bug Fixes

* **kiosk:** color History's Calendar days and body map with one easy-to-read load scale ([#284](https://github.com/brombomb/swonal-ui/issues/284)) ([454be8e](https://github.com/brombomb/swonal-ui/commit/454be8e63f875784840384331ca9fedcf093ece3))
* **kiosk:** give a Work-In partner the next routine step's exercise, mode and % ([#256](https://github.com/brombomb/swonal-ui/issues/256)) ([51f3a67](https://github.com/brombomb/swonal-ui/commit/51f3a67797d44cfd8975bb82926c7b1e89ffb91d))
* resolve AUTO step weights when a workout runs from the Companion ([#261](https://github.com/brombomb/swonal-ui/issues/261)) ([e5c8e53](https://github.com/brombomb/swonal-ui/commit/e5c8e53e009f031f70eeca9f306acdc43dd044b8))

## [2.33.0](https://github.com/brombomb/swonal-ui/compare/v2.32.0...v2.33.0) (2026-12-14)


### New Features

* **kiosk:** Auto-Adjust "First Set Only", adjust each exercise once per workout ([#304](https://github.com/brombomb/swonal-ui/issues/304)) ([ccefc1b](https://github.com/brombomb/swonal-ui/commit/ccefc1bf50875bd4c7eeaf1a615bf1613496f695))
* **kiosk:** award icons and a trophy case on the Awards tab ([#288](https://github.com/brombomb/swonal-ui/issues/288)) ([034bb2a](https://github.com/brombomb/swonal-ui/commit/034bb2a102dc918bc3fc4422eb9cc10385e8febe))
* **kiosk:** Strength tab in History ([#267](https://github.com/brombomb/swonal-ui/issues/267)) ([fbe2d94](https://github.com/brombomb/swonal-ui/commit/fbe2d944f4c28417ea098d2b9fbd588798adb1c7))
* **kiosk:** the first key on a number keypad replaces the number it opened on ([#303](https://github.com/brombomb/swonal-ui/issues/303)) ([f7c2195](https://github.com/brombomb/swonal-ui/commit/f7c219537367a66ec61b18116783caf19c17e2ae))
* **kiosk:** type the screen sleep timeout on a keypad ([#302](https://github.com/brombomb/swonal-ui/issues/302)) ([f9fd721](https://github.com/brombomb/swonal-ui/commit/f9fd721a0e1f6a506e0be01d57bc02ccc7ac5470))
* **kiosk:** weekly totals on the History calendar ([#244](https://github.com/brombomb/swonal-ui/issues/244)) ([0a906fc](https://github.com/brombomb/swonal-ui/commit/0a906fc98dbd4ed87d4777fc71f0978b7bdb6a40))
* **web:** the first key on the kiosk weight keypad replaces the shown weight ([#301](https://github.com/brombomb/swonal-ui/issues/301)) ([418e451](https://github.com/brombomb/swonal-ui/commit/418e451ce930d2abdb85fd4a37455c7aa947bd27))


### Bug Fixes

* **kiosk:** coach replies match what the kiosk did ([#275](https://github.com/brombomb/swonal-ui/issues/275)) ([745b4d9](https://github.com/brombomb/swonal-ui/commit/745b4d96ac0c773fca51cb021af2b6b8a7c6f6b4))
* **kiosk:** hide the nav bar again when a History panel closes ([#286](https://github.com/brombomb/swonal-ui/issues/286)) ([6ea6659](https://github.com/brombomb/swonal-ui/commit/6ea6659a2897192645e6d9904eb27e9085bf654d))
* **kiosk:** pay award repeats at the same rate as the ladder's last tier ([#287](https://github.com/brombomb/swonal-ui/issues/287)) ([6c1aaea](https://github.com/brombomb/swonal-ui/commit/6c1aaeab0aee28120499c711e97db0edef565bac))
* **server-app:** Companion Voice offers heard commands as a tap ([#276](https://github.com/brombomb/swonal-ui/issues/276)) ([f2458f6](https://github.com/brombomb/swonal-ui/commit/f2458f6f5f0756f6f0883824dff16ef949ffb030))

## [2.32.0](https://github.com/brombomb/swonal-ui/compare/v2.31.1...v2.32.0) (2026-12-14)


### New Features

* **kiosk:** per-profile Workout Screen settings to show, compact or hide optional cards ([#196](https://github.com/brombomb/swonal-ui/issues/196)) ([91c3e95](https://github.com/brombomb/swonal-ui/commit/91c3e95244848260c50748b7b831ea2f65cc305b))
* **kiosk:** read a lifter's Strength Score ([#263](https://github.com/brombomb/swonal-ui/issues/263)) ([1a757b4](https://github.com/brombomb/swonal-ui/commit/1a757b422162f594e4a672e80735c400bc2f91c3))
* **kiosk:** Strength Score line in the post-workout summary ([#264](https://github.com/brombomb/swonal-ui/issues/264)) ([0232f0d](https://github.com/brombomb/swonal-ui/commit/0232f0dcab6cf90386e7cf5929db2bf8757e4f28))
* **kiosk:** Strength Score on the profile pill ([#265](https://github.com/brombomb/swonal-ui/issues/265)) ([a39865e](https://github.com/brombomb/swonal-ui/commit/a39865e4beffde7f4a847663fd651686410d78cb))


### Bug Fixes

* **daemon:** fault and send WEIGHT OFF when telemetry frames keep failing ([#240](https://github.com/brombomb/swonal-ui/issues/240)) ([c923d97](https://github.com/brombomb/swonal-ui/commit/c923d97d254df739e0d2aea0b702c211770aa95a))
* **daemon:** restart a daemon whose telemetry loop stops ticking ([#254](https://github.com/brombomb/swonal-ui/issues/254)) ([c0a9946](https://github.com/brombomb/swonal-ui/commit/c0a9946bd04d3787c0edce50f67972e66de5b5ed))
* **kiosk:** allow Restart when the motor software isn't answering ([#243](https://github.com/brombomb/swonal-ui/issues/243)) ([c30c358](https://github.com/brombomb/swonal-ui/commit/c30c3581ec319cdb02a133848b50084281ced983))

## [2.31.1](https://github.com/brombomb/swonal-ui/compare/v2.31.0...v2.31.1) (2026-12-12)


### Bug Fixes

* **kiosk:** keep the on-device HTTPS Root CA across restarts ([#296](https://github.com/brombomb/swonal-ui/issues/296)) ([ee37e5d](https://github.com/brombomb/swonal-ui/commit/ee37e5dec5e143e32369b0db6b952e16a700ca2a))

## [2.31.0](https://github.com/brombomb/swonal-ui/compare/v2.30.0...v2.31.0) (2026-12-10)


### New Features

* **kiosk:** muscle body map on the History Summary ([#249](https://github.com/brombomb/swonal-ui/issues/249)) ([2a1638d](https://github.com/brombomb/swonal-ui/commit/2a1638dee79fd5909f8385cd0883531877cbe0b9))
* **kiosk:** points and progress on every award in the Awards tab ([#251](https://github.com/brombomb/swonal-ui/issues/251)) ([2bc098b](https://github.com/brombomb/swonal-ui/commit/2bc098bca69361efc582afe8fd76f325a6e625b3))
* **kiosk:** score headline and weekly streak section in the Awards tab ([#247](https://github.com/brombomb/swonal-ui/issues/247)) ([7d76cd9](https://github.com/brombomb/swonal-ui/commit/7d76cd97a55c238e0ab241a9bf653d50b71c38a3))
* **kiosk:** Strength Score rules and the move map ([#260](https://github.com/brombomb/swonal-ui/issues/260)) ([c76245f](https://github.com/brombomb/swonal-ui/commit/c76245f7349d5d01f2596a87b319124639540406))
* **kiosk:** volume view on the exercise progress chart ([#246](https://github.com/brombomb/swonal-ui/issues/246)) ([c28ffd9](https://github.com/brombomb/swonal-ui/commit/c28ffd9377ac6a85d721e34860455c82d81915d1))


### Bug Fixes

* **daemon:** answer a refused weight with an error instead of dropping the link ([#262](https://github.com/brombomb/swonal-ui/issues/262)) ([da263af](https://github.com/brombomb/swonal-ui/commit/da263af8c80da610c1c572da82e5cd5afd3c2aa8))
* **daemon:** keep restarting the daemon with a backoff instead of giving up ([#241](https://github.com/brombomb/swonal-ui/issues/241)) ([94772d2](https://github.com/brombomb/swonal-ui/commit/94772d24a0faae2412b4684b005238b7de9771d4))
* keep routine weights nobody changed when a routine is saved ([#266](https://github.com/brombomb/swonal-ui/issues/266)) ([345be45](https://github.com/brombomb/swonal-ui/commit/345be45caf803f4a119530d7c67d7304d5d6b86b))
* **kiosk:** describe Smart Flex and Eccentric Reduction by what they do, and say why a Companion weight was refused ([#270](https://github.com/brombomb/swonal-ui/issues/270)) ([6633e66](https://github.com/brombomb/swonal-ui/commit/6633e66eeb7e0e6003fcf21140e4530212a9098b))
* **kiosk:** hold the handle button while a Companion step's weight waits for the set to be logged ([#252](https://github.com/brombomb/swonal-ui/issues/252)) ([8fb2ec6](https://github.com/brombomb/swonal-ui/commit/8fb2ec63566a20961b1ff820ca8cd8419fd8e6ce))
* **kiosk:** keep an experimental mode's % in a saved routine and offer the full % range ([#259](https://github.com/brombomb/swonal-ui/issues/259)) ([ca726bf](https://github.com/brombomb/swonal-ui/commit/ca726bf2544fec29fcf3b73df40aa254f590571a))
* **kiosk:** tell the lifter when the motor software isn't answering ([#248](https://github.com/brombomb/swonal-ui/issues/248)) ([131f254](https://github.com/brombomb/swonal-ui/commit/131f2547edcfaae632a60d9b823e8a268ef22b8f))
* **kiosk:** turn the weight off when the lifter tells the coach "weight off" ([#257](https://github.com/brombomb/swonal-ui/issues/257)) ([69ca3d8](https://github.com/brombomb/swonal-ui/commit/69ca3d84df7517930c6bdea599422e7aa3e1763f))
* **server-app:** Companion builder shows a step's saved % and only modes the server can save ([#271](https://github.com/brombomb/swonal-ui/issues/271)) ([c852ee2](https://github.com/brombomb/swonal-ui/commit/c852ee2840e10374eb281750551bcc042cff1c52))
* **server-app:** declare a step's owed attachment to the daemon in home-server mode ([#242](https://github.com/brombomb/swonal-ui/issues/242)) ([7254a28](https://github.com/brombomb/swonal-ui/commit/7254a28d755f09ea077085813b52d168d1e36e33))
* **server-app:** say routine weights are pounds in the AI tools, so an update keeps them ([#258](https://github.com/brombomb/swonal-ui/issues/258)) ([c7e785b](https://github.com/brombomb/swonal-ui/commit/c7e785be509b728ffe72bfb05a77134e5059d059))

## [2.30.0](https://github.com/brombomb/swonal-ui/compare/v2.29.0...v2.30.0) (2026-12-10)


### New Features

* **history:** add muscle recovery and readiness dashboard ([#231](https://github.com/brombomb/swonal-ui/issues/231)) ([d39c2c7](https://github.com/brombomb/swonal-ui/commit/d39c2c7040e43be65fb514016c0585863bffb996))
* **kiosk:** ladders and badges in the Awards tab ([#211](https://github.com/brombomb/swonal-ui/issues/211)) ([f73a353](https://github.com/brombomb/swonal-ui/commit/f73a353e929960560a0ba37bdff53d2b0bfd8ae3))
* **kiosk:** type a routine block's rest on a keypad ([#236](https://github.com/brombomb/swonal-ui/issues/236)) ([92e38f0](https://github.com/brombomb/swonal-ui/commit/92e38f08cd290f003cdf42ad7bc09725521dfdf5))


### Bug Fixes

* **daemon:** stay up and keep reconnecting when the first motor link bring-up fails ([#239](https://github.com/brombomb/swonal-ui/issues/239)) ([25d6731](https://github.com/brombomb/swonal-ui/commit/25d673156a0f43c0a73cd20061134655704b9f87))
* **kiosk:** line up the History Summary's LAST pills with Week and Month ([#237](https://github.com/brombomb/swonal-ui/issues/237)) ([f107d72](https://github.com/brombomb/swonal-ui/commit/f107d72f0708741290bdcb13c9c75f1518962f09))

## [2.29.0](https://github.com/brombomb/swonal-ui/compare/v2.28.0...v2.29.0) (2026-12-08)


### New Features

* **kiosk,release:** sync tonal-daemon in OTA updates and fix Update Available click handling ([#233](https://github.com/brombomb/swonal-ui/issues/233)) ([72f3403](https://github.com/brombomb/swonal-ui/commit/72f34039c0d070c1a6dd25ee7c318f5f69326401))
* **kiosk:** add system Disable Stock Tonal toggle and Screen Brightness slider ([#232](https://github.com/brombomb/swonal-ui/issues/232)) ([6a18c42](https://github.com/brombomb/swonal-ui/commit/6a18c425e4a3f53984e5a584750e501b23b261ac))

## [2.28.0](https://github.com/brombomb/swonal-ui/compare/v2.27.0...v2.28.0) (2026-12-08)


### New Features

* **kiosk:** −1 / +1 on COMPLETED REPS to correct a rep the board missed ([#190](https://github.com/brombomb/swonal-ui/issues/190)) ([0988287](https://github.com/brombomb/swonal-ui/commit/098828740c2de591a30ec67389ab810fcc990b28))
* **kiosk:** add Converse with Agent live voice session (Hermes Gateway) ([#131](https://github.com/brombomb/swonal-ui/issues/131)) ([6b8e047](https://github.com/brombomb/swonal-ui/commit/6b8e0478632116e22a3a0b132807e4fe4a7ac972))
* **kiosk:** award medals on the History calendar ([#216](https://github.com/brombomb/swonal-ui/issues/216)) ([831e979](https://github.com/brombomb/swonal-ui/commit/831e979f83fb669c111f1a907d14a797acc1c872))
* **kiosk:** award queries and award text ([#205](https://github.com/brombomb/swonal-ui/issues/205)) ([7b96126](https://github.com/brombomb/swonal-ui/commit/7b96126eb014822f6bd95c1b6a30299483d648ee))
* **kiosk:** awards card in the post-workout summary ([#207](https://github.com/brombomb/swonal-ui/issues/207)) ([3a4708a](https://github.com/brombomb/swonal-ui/commit/3a4708a58da16115da734ce67ac0fc28d37199a3))
* **kiosk:** awards on workout detail and Lifetime ([#214](https://github.com/brombomb/swonal-ui/issues/214)) ([0e8e17f](https://github.com/brombomb/swonal-ui/commit/0e8e17fc93ff328a1d1e4ec23579fc45c4b15013))
* **kiosk:** Awards tab in History ([#209](https://github.com/brombomb/swonal-ui/issues/209)) ([9a7d5e7](https://github.com/brombomb/swonal-ui/commit/9a7d5e792f64bd902b6b16f14437ef0c104573b2))
* **kiosk:** celebrate awards when a set earns them ([#210](https://github.com/brombomb/swonal-ui/issues/210)) ([b65edfc](https://github.com/brombomb/swonal-ui/commit/b65edfc0a93907d7878bea85667cf1db071bdf00))
* **kiosk:** turn the backlight fully off while the screen sleeps (root) ([#186](https://github.com/brombomb/swonal-ui/issues/186)) ([55c51a1](https://github.com/brombomb/swonal-ui/commit/55c51a12f9cfac1126b4795b849fb1bc283ee9de))
* **kiosk:** type a routine step's weight, sets and reps on a keypad ([#212](https://github.com/brombomb/swonal-ui/issues/212)) ([3b3ac7e](https://github.com/brombomb/swonal-ui/commit/3b3ac7e993ac7481114e8777435c14a20df9b78e))


### Bug Fixes

* **kiosk:** update RepAdjustRepositoryTest to call setPartnerMode(true) ([374bc00](https://github.com/brombomb/swonal-ui/commit/374bc00e0f7135b669e26db610bf7fc856462bf9))

## [2.27.0](https://github.com/brombomb/swonal-ui/compare/v2.26.1...v2.27.0) (2026-12-07)


### New Features

* **wear-mobile:** auto-update with BSDIFF40 deltas, matching Wear APK push, and Find Tonal rescan ([#226](https://github.com/brombomb/swonal-ui/issues/226)) ([e413d1e](https://github.com/brombomb/swonal-ui/commit/e413d1e6661d1daafaf1d44c8c943fb44b3c84ab))

## [2.26.1](https://github.com/brombomb/swonal-ui/compare/v2.26.0...v2.26.1) (2026-12-07)


### Bug Fixes

* **kiosk:** save local DB backups and exports natively and handle GeckoView downloads ([#228](https://github.com/brombomb/swonal-ui/issues/228)) ([029cbf0](https://github.com/brombomb/swonal-ui/commit/029cbf0b7c2e7d41faadf359dca90d21e235f914))

## [2.26.0](https://github.com/brombomb/swonal-ui/compare/v2.25.0...v2.26.0) (2026-12-07)


### New Features

* **kiosk,release:** generate and verify BSDIFF40 deltas from the last 5 stable releases ([#225](https://github.com/brombomb/swonal-ui/issues/225)) ([8c75442](https://github.com/brombomb/swonal-ui/commit/8c75442a0f427a742b724f1ed5b9085994437c26))
* **server-app:** responsive desktop Sync Hub workspace, live Tonal status, and catalog-only Docker seeding ([#224](https://github.com/brombomb/swonal-ui/issues/224)) ([7fbb14a](https://github.com/brombomb/swonal-ui/commit/7fbb14a1c451c18d4c4c3aa05e29e56e9d8242bc))

## [2.25.0](https://github.com/brombomb/swonal-ui/compare/v2.24.0...v2.25.0) (2026-12-07)


### New Features

* **kiosk:** award rules engine for achievements ([#202](https://github.com/brombomb/swonal-ui/issues/202)) ([b61808a](https://github.com/brombomb/swonal-ui/commit/b61808aee0cbdaf4c61ea331cea08d6049f378e6))
* **kiosk:** copy a routine to another lifter from the Workout Library ([#213](https://github.com/brombomb/swonal-ui/issues/213)) ([f566c01](https://github.com/brombomb/swonal-ui/commit/f566c0129c8bbaa6fce137fc274b4b47e88e62c3))
* **wear-mobile:** native Jetpack Compose 4-tab Android Companion with Swonal branding and mDNS discovery ([#198](https://github.com/brombomb/swonal-ui/issues/198)) ([185e456](https://github.com/brombomb/swonal-ui/commit/185e456f250325f74c5d7c2ae66bd3858a90e308))

## [2.24.0](https://github.com/brombomb/swonal-ui/compare/v2.23.0...v2.24.0) (2026-12-07)


### New Features

* **docker:** build and publish multi-arch server/MCP container images to GHCR ([#194](https://github.com/brombomb/swonal-ui/issues/194)) ([9bad831](https://github.com/brombomb/swonal-ui/commit/9bad831a4c070f7c9a8e594e295e8a9438e9aedf))

## [2.23.0](https://github.com/brombomb/swonal-ui/compare/v2.22.0...v2.23.0) (2026-12-07)


### New Features

* **daemon,kiosk,server-app:** add opt-in experimental Tonal V1 firmware ROM resistance modes ([#128](https://github.com/brombomb/swonal-ui/issues/128)) ([b6978ee](https://github.com/brombomb/swonal-ui/commit/b6978ee62e9cb46b6dc08aaef71c5d5f38a1839c))
* group household profiles in a dropdown ([#193](https://github.com/brombomb/swonal-ui/issues/193)) ([e8a5d76](https://github.com/brombomb/swonal-ui/commit/e8a5d76908f9e9bf14eff81397b312e358bc4af3))
* **kiosk,server-app,wear:** add wearable heart rate monitoring, Pixel Watch 5 Wear OS companion, and Google Health Connect ([#160](https://github.com/brombomb/swonal-ui/issues/160)) ([9072cbf](https://github.com/brombomb/swonal-ui/commit/9072cbffc1fd43a2c534cacf88b00d1c2c9232ed))
* **kiosk:** award celebration design for the PR overlay ([#203](https://github.com/brombomb/swonal-ui/issues/203)) ([20b6bba](https://github.com/brombomb/swonal-ui/commit/20b6bba68798537eb863bffc240af397d5ddbbd7))
* **kiosk:** History Summary opens on the last 7 days, with 7/30-day windows ([#201](https://github.com/brombomb/swonal-ui/issues/201)) ([dd3ba36](https://github.com/brombomb/swonal-ui/commit/dd3ba36b4f4364dbf23986e6f236fb6a8cab65ae))
* **kiosk:** make the new History the only History; open it on Summary (History PR 16) ([#200](https://github.com/brombomb/swonal-ui/issues/200)) ([ee9e00c](https://github.com/brombomb/swonal-ui/commit/ee9e00c4e3f0cb92b9640208d7ecb9b45e9ab94e))
* **kiosk:** per-profile rest timer settings (On/Off and Default Rest) ([#191](https://github.com/brombomb/swonal-ui/issues/191)) ([e374122](https://github.com/brombomb/swonal-ui/commit/e37412287f8281daf7ff0554cc3f50adecc64354))
* **kiosk:** weekly streak flame on the active lifter's pill ([#204](https://github.com/brombomb/swonal-ui/issues/204)) ([62096ed](https://github.com/brombomb/swonal-ui/commit/62096edc8aac9ac73dddb93081296da15eb1a63a))


### Bug Fixes

* **kiosk:** enable StreakFlame unconditionally after PR [#200](https://github.com/brombomb/swonal-ui/issues/200) removed tryNewHistory ([cfec4eb](https://github.com/brombomb/swonal-ui/commit/cfec4eb22569bd6592a5516bf9821aa0e7a59519))
* **kiosk:** PR celebration review fixes that [#184](https://github.com/brombomb/swonal-ui/issues/184) left out ([#178](https://github.com/brombomb/swonal-ui/issues/178)) ([b72b893](https://github.com/brombomb/swonal-ui/commit/b72b8930e82c3f62d4269600a98e163135f7aacb))
* **kiosk:** read the Lifetime tab's numbers under one database lock ([#187](https://github.com/brombomb/swonal-ui/issues/187)) ([89db9e0](https://github.com/brombomb/swonal-ui/commit/89db9e01cdfd577cec0d763a41fbd379debd5a71))
* **work-in:** let lifters choose their partner ([#195](https://github.com/brombomb/swonal-ui/issues/195)) ([004fb70](https://github.com/brombomb/swonal-ui/commit/004fb703771d4b18d177c41839b02781b4947222))

## [2.22.0](https://github.com/brombomb/swonal-ui/compare/v2.21.0...v2.22.0) (2026-12-07)


### New Features

* **kiosk,release:** add incremental BSDIFF40 delta APK updates ([#171](https://github.com/brombomb/swonal-ui/issues/171)) ([208b7bc](https://github.com/brombomb/swonal-ui/commit/208b7bc15e41ae9acf898e85df475bb92319bab0))

## [2.21.0](https://github.com/brombomb/swonal-ui/compare/v2.20.0...v2.21.0) (2026-12-06)


### New Features

* **kiosk:** rep countdown cues for routine sets ([#150](https://github.com/brombomb/swonal-ui/issues/150)) ([c461776](https://github.com/brombomb/swonal-ui/commit/c46177626458665151dd00618df9fccbeb5a6157))
* **server-app:** explain exercise sides to MCP agents and add a sides filter ([#188](https://github.com/brombomb/swonal-ui/issues/188)) ([9306673](https://github.com/brombomb/swonal-ui/commit/930667310aff464134ed3a7d49022d121347861f))


### Bug Fixes

* **kiosk:** exercise chart review fixes that [#184](https://github.com/brombomb/swonal-ui/issues/184) left out ([#180](https://github.com/brombomb/swonal-ui/issues/180)) ([baa0c71](https://github.com/brombomb/swonal-ui/commit/baa0c71c992ec782b3e6aee157fb181028ce18ab))
* **kiosk:** Exercises tab and history page review fixes that [#184](https://github.com/brombomb/swonal-ui/issues/184) left out ([#179](https://github.com/brombomb/swonal-ui/issues/179)) ([cab7b6f](https://github.com/brombomb/swonal-ui/commit/cab7b6f5ac61cedd38b093b8492c6dae516a2924))
* **kiosk:** History data-layer review fixes that [#184](https://github.com/brombomb/swonal-ui/issues/184) left out ([#173](https://github.com/brombomb/swonal-ui/issues/173)) ([f599198](https://github.com/brombomb/swonal-ui/commit/f5991987e79526ad4898a0cbf45866faf3eca494))
* **kiosk:** History edit/delete review fixes that [#184](https://github.com/brombomb/swonal-ui/issues/184) left out ([#183](https://github.com/brombomb/swonal-ui/issues/183)) ([2be38ca](https://github.com/brombomb/swonal-ui/commit/2be38ca691ef2039a7cccc2b449d2c010c078363))
* **kiosk:** History Summary review fixes that [#184](https://github.com/brombomb/swonal-ui/issues/184) left out ([#175](https://github.com/brombomb/swonal-ui/issues/175)) ([2d8039e](https://github.com/brombomb/swonal-ui/commit/2d8039e0462cfb58148d0f096d886a34a7c88dcb))
* **kiosk:** Last time review fixes that [#184](https://github.com/brombomb/swonal-ui/issues/184) left out ([#181](https://github.com/brombomb/swonal-ui/issues/181)) ([defa117](https://github.com/brombomb/swonal-ui/commit/defa117a2187c7b7ce3a0c19e903740e37998300))
* **kiosk:** PRs tab review fixes that [#184](https://github.com/brombomb/swonal-ui/issues/184) left out ([#176](https://github.com/brombomb/swonal-ui/issues/176)) ([950c6d0](https://github.com/brombomb/swonal-ui/commit/950c6d0c60fed483d0dfab5d7f11177ada68b61f))
* **kiosk:** redraw the calendar when the local date changes ([#174](https://github.com/brombomb/swonal-ui/issues/174)) ([c4c77e4](https://github.com/brombomb/swonal-ui/commit/c4c77e4c90765b56b450a5ace576c61ff2c1a193))
* **kiosk:** workout detail review fixes that [#184](https://github.com/brombomb/swonal-ui/issues/184) left out ([#182](https://github.com/brombomb/swonal-ui/issues/182)) ([78a16ba](https://github.com/brombomb/swonal-ui/commit/78a16baabf7671694c1a9d7c94b0eeaaa6d9d0c1))
* **server-app:** eliminate companion footer scroll jank and add bootstrap loading feedback ([#167](https://github.com/brombomb/swonal-ui/issues/167)) ([2565db1](https://github.com/brombomb/swonal-ui/commit/2565db1c53b4daede9e9e97284e810577454883f))

## [2.20.0](https://github.com/brombomb/swonal-ui/compare/v2.19.0...v2.20.0) (2026-12-06)


### New Features

* **kiosk,server-app:** show alternating and one-side moves on the workout screen ([#189](https://github.com/brombomb/swonal-ui/issues/189)) ([0fe359c](https://github.com/brombomb/swonal-ui/commit/0fe359c2bf9b0e7a0ec2cca96dfa6f1deb9227cb))
* **kiosk,web:** never turn the weight off for an app change; the kiosk owes a Companion's step load ([#130](https://github.com/brombomb/swonal-ui/issues/130)) ([dc34638](https://github.com/brombomb/swonal-ui/commit/dc34638f4aa38d8646332831343349b5d794a4a3))
* **kiosk:** retract a deleted workout's Swocial post (NIP-09) ([#157](https://github.com/brombomb/swonal-ui/issues/157)) ([045b488](https://github.com/brombomb/swonal-ui/commit/045b488a0d726e92ad6de8ca51a880a29d05bd4a))
* **server-app:** tell MCP agents what each resistance mode does ([#149](https://github.com/brombomb/swonal-ui/issues/149)) ([5ddcf53](https://github.com/brombomb/swonal-ui/commit/5ddcf530b4e4b9fbdb18945e3778b14aa3f326bb))


### Bug Fixes

* **kiosk,installer:** disable stock Tonal app during motor takeover to stop background crashes ([#168](https://github.com/brombomb/swonal-ui/issues/168)) ([11e31c0](https://github.com/brombomb/swonal-ui/commit/11e31c0208bf30ffe48c02f64d2e7dc63a85b6f2))
* **kiosk:** prevent Swocial code generation from hanging on API 23 ([#169](https://github.com/brombomb/swonal-ui/issues/169)) ([97dcb66](https://github.com/brombomb/swonal-ui/commit/97dcb66c0bbf0cd56f64432fe101350ef77b7a9c))

## [2.19.0](https://github.com/brombomb/swonal-ui/compare/v2.18.0...v2.19.0) (2026-12-06)


### New Features

* **kiosk:** complete History rework UI tabs, charts, Last time, PR celebration, edit/delete & fixups ([#184](https://github.com/brombomb/swonal-ui/issues/184)) ([531d40e](https://github.com/brombomb/swonal-ui/commit/531d40efffec076d3225a9e4baf647e78997f8ee))

## [2.18.0](https://github.com/brombomb/swonal-ui/compare/v2.17.0...v2.18.0) (2026-12-06)


### New Features

* **docker,docs:** add standalone server-only docker compose and setup guide ([#166](https://github.com/brombomb/swonal-ui/issues/166)) ([3739ed0](https://github.com/brombomb/swonal-ui/commit/3739ed0813b8322a6787e2fe9c2e37345bd2246c))
* **kiosk,server-app:** History rework (week start, PR log, tabs, charts, edits & sync) ([#148](https://github.com/brombomb/swonal-ui/issues/148)) ([349baab](https://github.com/brombomb/swonal-ui/commit/349baabc30d3eab817d626da59496c6f5beead0f))

## [2.17.0](https://github.com/brombomb/swonal-ui/compare/v2.16.1...v2.17.0) (2026-12-06)


### New Features

* record the routine's plan on each set (target reps, target weight, block and step) ([#103](https://github.com/brombomb/swonal-ui/issues/103)) ([0d4597e](https://github.com/brombomb/swonal-ui/commit/0d4597e200d31bba5e6bd9dbfdf1422d992a29cd))

## [2.16.1](https://github.com/brombomb/swonal-ui/compare/v2.16.0...v2.16.1) (2026-12-06)


### Bug Fixes

* **kiosk,server-app:** record the lifter on each set ([#132](https://github.com/brombomb/swonal-ui/issues/132)) ([ac70a2a](https://github.com/brombomb/swonal-ui/commit/ac70a2a42ec18023bd093861f548cd65b41bac47))
* **kiosk:** keep and edit the Smart Flex percentage in the routine builder ([#153](https://github.com/brombomb/swonal-ui/issues/153)) ([216e4e6](https://github.com/brombomb/swonal-ui/commit/216e4e6040ca7610b15ce5891e26cbe4f5ad54e9))

## [2.16.0](https://github.com/brombomb/swonal-ui/compare/v2.15.0...v2.16.0) (2026-12-06)


### New Features

* **daemon:** restart tonal-daemon if it exits ([#93](https://github.com/brombomb/swonal-ui/issues/93)) ([6c692cf](https://github.com/brombomb/swonal-ui/commit/6c692cf001b9e3d8ce47112f3d2e93ebe459e5df))


### Bug Fixes

* **kiosk:** tell the lifter when a phone's set log ends their live set ([#162](https://github.com/brombomb/swonal-ui/issues/162)) ([d436626](https://github.com/brombomb/swonal-ui/commit/d436626ec5d9c200237f46665056244a46a03a08))

## [2.15.0](https://github.com/brombomb/swonal-ui/compare/v2.14.0...v2.15.0) (2026-12-05)


### New Features

* archive routines and sort the routine list (newest, recently done, A-Z) ([#156](https://github.com/brombomb/swonal-ui/issues/156)) ([e965111](https://github.com/brombomb/swonal-ui/commit/e96511144d95c4ef0ef1f78782a753091e2521e0))
* **kiosk,server-app:** Auto-Adjust Weights and AUTO routine weight ([#75](https://github.com/brombomb/swonal-ui/issues/75)) ([86d641c](https://github.com/brombomb/swonal-ui/commit/86d641c94ba2a7e86b448a7595ef2c8b0f506ad1))
* **kiosk:** new History screen shell behind a "Try new History" switch ([#134](https://github.com/brombomb/swonal-ui/issues/134)) ([453f682](https://github.com/brombomb/swonal-ui/commit/453f68218173de8264d8201b4bda04cc7189a53f))
* **server-app:** MCP get_workout_history with new records, next-weight hint and effort ([#151](https://github.com/brombomb/swonal-ui/issues/151)) ([f3e9b0f](https://github.com/brombomb/swonal-ui/commit/f3e9b0f71d6de5556af349a6cff334265ae7924c))


### Bug Fixes

* **catalog:** seven moves use the attachment a Tonal uses; add Barbell Bench Press ([#152](https://github.com/brombomb/swonal-ui/issues/152)) ([b05722a](https://github.com/brombomb/swonal-ui/commit/b05722a09b63dedc393a8b7ee0b1500900e3b7b7))
* **ci:** trigger PR auto-labeler via workflow_run instead of pull_request_target ([b04af6c](https://github.com/brombomb/swonal-ui/commit/b04af6cb6c0cdaefb9613c9c7b795070f76b52ec))
* **server-app:** lower the companion's base weight for Smart Flex too ([#154](https://github.com/brombomb/swonal-ui/issues/154)) ([d0f3d91](https://github.com/brombomb/swonal-ui/commit/d0f3d91d4a811d0c5083aa6abd71f803d81dff8f))

## [2.14.0](https://github.com/brombomb/swonal-ui/compare/v2.13.0...v2.14.0) (2026-12-05)


### New Features

* **kiosk:** remember each lifter's settings per exercise ([#74](https://github.com/brombomb/swonal-ui/issues/74)) ([d79edc1](https://github.com/brombomb/swonal-ui/commit/d79edc1268a20f5af8bb2b58f661c1b7cdaf9858))

## [2.13.0](https://github.com/brombomb/swonal-ui/compare/v2.12.3...v2.13.0) (2026-12-05)


### New Features

* **kiosk,server:** never switch or change the motor under load from another client ([#73](https://github.com/brombomb/swonal-ui/issues/73)) ([149682f](https://github.com/brombomb/swonal-ui/commit/149682f6cf2258cbcd2b9f9c0cb161d0a0a57e3e))

## [2.12.3](https://github.com/brombomb/swonal-ui/compare/v2.12.2...v2.12.3) (2026-12-02)


### Bug Fixes

* **daemon:** follow-ups from [#94](https://github.com/brombomb/swonal-ui/issues/94)'s last review rounds ([#125](https://github.com/brombomb/swonal-ui/issues/125)) ([046bf5b](https://github.com/brombomb/swonal-ui/commit/046bf5b04e37f229eefd8b348d51d0f39ae152ec))

## [2.12.2](https://github.com/brombomb/swonal-ui/compare/v2.12.1...v2.12.2) (2026-12-01)


### Bug Fixes

* **kiosk,server-app:** rep-prompt follow-ups from [#56](https://github.com/brombomb/swonal-ui/issues/56)'s last review round ([#95](https://github.com/brombomb/swonal-ui/issues/95)) ([93db818](https://github.com/brombomb/swonal-ui/commit/93db8181337e57bc163cce60dc7ad396fc8fd1ea))

## [2.12.1](https://github.com/brombomb/swonal-ui/compare/v2.12.0...v2.12.1) (2026-12-01)


### Bug Fixes

* **daemon:** disengage and confirm before leaving FAULT or opening the motor link ([#94](https://github.com/brombomb/swonal-ui/issues/94)) ([aa45f21](https://github.com/brombomb/swonal-ui/commit/aa45f21ee725a4312135766d949a90271de50e8b))

## [2.12.0](https://github.com/brombomb/swonal-ui/compare/v2.11.0...v2.12.0) (2026-12-01)


### New Features

* **catalog:** 95 more built-in exercises ([#116](https://github.com/brombomb/swonal-ui/issues/116)) ([8790311](https://github.com/brombomb/swonal-ui/commit/8790311d4d1d22181abe8eb07d50d2bf02df3f12))
* **kiosk:** optional per-profile Auto-Complete Set timer ([#58](https://github.com/brombomb/swonal-ui/issues/58)) ([ce73900](https://github.com/brombomb/swonal-ui/commit/ce739009c223e168d2eccb271bbb96f9e8db818b))


### Bug Fixes

* **daemon:** reconnect follow-ups from [#21](https://github.com/brombomb/swonal-ui/issues/21)'s last review round ([#87](https://github.com/brombomb/swonal-ui/issues/87)) ([fb89927](https://github.com/brombomb/swonal-ui/commit/fb89927a52ba61fc63aa46db1e6d2d42f773196a))

## [2.11.0](https://github.com/brombomb/swonal-ui/compare/v2.10.0...v2.11.0) (2026-12-01)


### New Features

* muscle groups, sides, place and tracking for exercises (part 3 of 3 for [#30](https://github.com/brombomb/swonal-ui/issues/30)) ([#111](https://github.com/brombomb/swonal-ui/issues/111)) ([53b312d](https://github.com/brombomb/swonal-ui/commit/53b312d951423976d43095c41f734786aa5eb776))


### Bug Fixes

* **android-kiosk:** warn that Restart retracts the cables; say what Shut Down really turns off ([#113](https://github.com/brombomb/swonal-ui/issues/113)) ([fe1b60f](https://github.com/brombomb/swonal-ui/commit/fe1b60f537dfe84b2b765527b05c7249ca9cde33))
* **kiosk:** reconnect to the daemon after a handshake fails fast ([#112](https://github.com/brombomb/swonal-ui/issues/112)) ([5977577](https://github.com/brombomb/swonal-ui/commit/59775776d4db08deef4cdfb4e187991a4e48b635))

## [2.10.0](https://github.com/brombomb/swonal-ui/compare/v2.9.0...v2.10.0) (2026-12-01)


### New Features

* **kiosk,docs:** add safety & liability disclaimer and first-launch acknowledgment ([#110](https://github.com/brombomb/swonal-ui/issues/110)) ([a59f5a5](https://github.com/brombomb/swonal-ui/commit/a59f5a5fa249a056df81b224f4fd458cc35e3855))

## [2.9.0](https://github.com/brombomb/swonal-ui/compare/v2.8.0...v2.9.0) (2026-12-01)


### New Features

* built-in exercises follow the catalog on every start (part 2 of 3 for [#30](https://github.com/brombomb/swonal-ui/issues/30)) ([#101](https://github.com/brombomb/swonal-ui/issues/101)) ([83144b1](https://github.com/brombomb/swonal-ui/commit/83144b100a63740fb6b563fb0c37233309e88eb5))


### Bug Fixes

* **kiosk:** keep the newer edit, deletion and unsynced flag when an exercise id remap meets an existing row ([#104](https://github.com/brombomb/swonal-ui/issues/104)) ([48d3d10](https://github.com/brombomb/swonal-ui/commit/48d3d10948e2cd2d8222bc75fd79c37ea7ee07c9))

## [2.8.0](https://github.com/brombomb/swonal-ui/compare/v2.7.1...v2.8.0) (2026-11-30)


### New Features

* **daemon:** refuse flagged app loads while the weight is engaged ([#78](https://github.com/brombomb/swonal-ui/issues/78)) ([955540f](https://github.com/brombomb/swonal-ui/commit/955540fe471c23f09d4b94141cc874c5708e21f5))

## [2.7.1](https://github.com/brombomb/swonal-ui/compare/v2.7.0...v2.7.1) (2026-11-30)


### Bug Fixes

* **server-app:** run the daily backup after restarts, not only 24 h after start ([#98](https://github.com/brombomb/swonal-ui/issues/98)) ([d75c073](https://github.com/brombomb/swonal-ui/commit/d75c073c79e19102e7ce539430ed8f83ef2a43c2))

## [2.7.0](https://github.com/brombomb/swonal-ui/compare/v2.6.1...v2.7.0) (2026-11-30)


### New Features

* **kiosk:** arm-setup diagram replaces the H/R/A target box ([#89](https://github.com/brombomb/swonal-ui/issues/89)) ([2a0740b](https://github.com/brombomb/swonal-ui/commit/2a0740b6c8883ca85f7f114882c0b0dcf6af7ab7))
* one exercise catalog file for the server and the kiosk (part 1 of 3 for [#30](https://github.com/brombomb/swonal-ui/issues/30)) ([#67](https://github.com/brombomb/swonal-ui/issues/67)) ([ccfa9aa](https://github.com/brombomb/swonal-ui/commit/ccfa9aae1ec5fef397bf6b68f5766c8532686079))
* **routines:** pick the accessory per exercise and set a default per lifter ([#31](https://github.com/brombomb/swonal-ui/issues/31)) ([7e6e71c](https://github.com/brombomb/swonal-ui/commit/7e6e71c205cf4295771bcabbc53c00137f967700))
* the kiosk's dial and steppers use the daemon's configured weight range ([#91](https://github.com/brombomb/swonal-ui/issues/91)) ([8b79806](https://github.com/brombomb/swonal-ui/commit/8b79806cf9f7023edc66a5e099630e1cb2ae7dc0))


### Bug Fixes

* **kiosk,server-app:** send the companion's weight profile in lower case, allow smart_flex ([#92](https://github.com/brombomb/swonal-ui/issues/92)) ([239f0ff](https://github.com/brombomb/swonal-ui/commit/239f0ffedfb7d1273102887bbdde5e6417f4b4e6))
* **server-app:** reject invalid Nostr relay lists instead of falling back to public relays ([#88](https://github.com/brombomb/swonal-ui/issues/88)) ([74c81ac](https://github.com/brombomb/swonal-ui/commit/74c81acd8b9225607c61bd322f445e621fecd782))

## [2.6.1](https://github.com/brombomb/swonal-ui/compare/v2.6.0...v2.6.1) (2026-11-30)


### Bug Fixes

* **daemon:** pair the expect_accessory reply with its own save result ([#84](https://github.com/brombomb/swonal-ui/issues/84)) ([b6fc9ac](https://github.com/brombomb/swonal-ui/commit/b6fc9ac78a3b2c0583c953f5018f9f2a0f3edb28))
* **kiosk:** wait for the stock motor handoff ([#86](https://github.com/brombomb/swonal-ui/issues/86)) ([1c48b32](https://github.com/brombomb/swonal-ui/commit/1c48b323fb7aa4020f1982e83fc9f5588518acb0))

## [2.6.0](https://github.com/brombomb/swonal-ui/compare/v2.5.0...v2.6.0) (2026-11-29)


### New Features

* **android-kiosk:** add Sleep, Restart and Shut Down to Quick Preferences ([b21b1bd](https://github.com/brombomb/swonal-ui/commit/b21b1bd9bf39cb25aaede530961f1046abce6d5c))
* **daemon:** hold button engages while the app owes an attachment ([#80](https://github.com/brombomb/swonal-ui/issues/80)) ([d8bbabc](https://github.com/brombomb/swonal-ui/commit/d8bbabcb6800f205eeaf1eb91917de43e565d3de))


### Bug Fixes

* **kiosk,server-app:** log the counted reps after weight off, ask when none were counted ([#56](https://github.com/brombomb/swonal-ui/issues/56)) ([b47ce7c](https://github.com/brombomb/swonal-ui/commit/b47ce7c4a1c5f1d32a2399b18eae5fe2a02da121))

## [2.5.0](https://github.com/brombomb/swonal-ui/compare/v2.4.2...v2.5.0) (2026-11-29)


### New Features

* support ankle straps as an accessory (ANKLE_STRAPS) ([#65](https://github.com/brombomb/swonal-ui/issues/65)) ([7128983](https://github.com/brombomb/swonal-ui/commit/7128983fcf3c8d13fb893ef5f69bbf01214d76e2))


### Bug Fixes

* **kiosk:** name the daemon's boot scripts in the back-to-stock notices ([#66](https://github.com/brombomb/swonal-ui/issues/66)) ([31a802b](https://github.com/brombomb/swonal-ui/commit/31a802bad80aaf22a3e534c74dfe7986b31607ef))

## [2.4.2](https://github.com/brombomb/swonal-ui/compare/v2.4.1...v2.4.2) (2026-11-29)


### Bug Fixes

* **daemon:** reconnect to the motor board after its USB link resets ([#21](https://github.com/brombomb/swonal-ui/issues/21)) ([2f9e32b](https://github.com/brombomb/swonal-ui/commit/2f9e32bc70eab0c71a19f91f1c478219b6c3c4e0))
* **kiosk,server-app:** follow-ups to [#17](https://github.com/brombomb/swonal-ui/issues/17) from its last review ([#68](https://github.com/brombomb/swonal-ui/issues/68)) ([932f06c](https://github.com/brombomb/swonal-ui/commit/932f06c2fdacb3fad7aa434ccb18e8f533adc142))

## [2.4.1](https://github.com/brombomb/swonal-ui/compare/v2.4.0...v2.4.1) (2026-11-28)


### Bug Fixes

* **server-app,kiosk:** reject routines that reference unknown exercises ([#17](https://github.com/brombomb/swonal-ui/issues/17)) ([afdf831](https://github.com/brombomb/swonal-ui/commit/afdf831246175eec96eac12c202cb2ef2adbadc8))

## [2.4.0](https://github.com/brombomb/swonal-ui/compare/v2.3.6...v2.4.0) (2026-11-28)


### New Features

* **kiosk,server:** main-screen dynamic mode % extra-load controls ([#38](https://github.com/brombomb/swonal-ui/issues/38)) ([8a7fa1d](https://github.com/brombomb/swonal-ui/commit/8a7fa1d8f9eb3f914f321d1f043201c453e9ca34))


### Bug Fixes

* **kiosk:** only take over the motor at boot when the swonal daemon is installed ([#57](https://github.com/brombomb/swonal-ui/issues/57)) ([9279896](https://github.com/brombomb/swonal-ui/commit/9279896e7b1343896a5e2e3338c12f63811fac61))
* **server-app,kiosk:** refuse to delete an exercise that a saved routine uses ([#19](https://github.com/brombomb/swonal-ui/issues/19)) ([3fb7b44](https://github.com/brombomb/swonal-ui/commit/3fb7b44377bfc4ecf3052caf249c545a571f357e))

## [2.3.6](https://github.com/brombomb/swonal-ui/compare/v2.3.5...v2.3.6) (2026-11-28)


### Bug Fixes

* **kiosk:** clear exercise notes on PATCH like server-app ([#55](https://github.com/brombomb/swonal-ui/issues/55)) ([3651fa7](https://github.com/brombomb/swonal-ui/commit/3651fa79b9ac419f1c14653f0704a1f6088bb20c))

## [2.3.5](https://github.com/brombomb/swonal-ui/compare/v2.3.4...v2.3.5) (2026-11-28)


### Bug Fixes

* **kiosk:** show a library tile that sits alone on its row ([#51](https://github.com/brombomb/swonal-ui/issues/51)) ([e884161](https://github.com/brombomb/swonal-ui/commit/e884161b9e0a2eaac89dcd44934ac274434bd00e))

## [2.3.4](https://github.com/brombomb/swonal-ui/compare/v2.3.3...v2.3.4) (2026-11-28)


### Bug Fixes

* **server-app:** keep relays saved before the Nostr identity is created ([#59](https://github.com/brombomb/swonal-ui/issues/59)) ([2f33f3e](https://github.com/brombomb/swonal-ui/commit/2f33f3e79a1f98edb2584e26c2bcadb5da7cda0c))

## [2.3.3](https://github.com/brombomb/swonal-ui/compare/v2.3.2...v2.3.3) (2026-11-28)


### Bug Fixes

* **server-app,kiosk:** a set with 0 completed reps never becomes a PR ([#18](https://github.com/brombomb/swonal-ui/issues/18)) ([08d8959](https://github.com/brombomb/swonal-ui/commit/08d8959324c4aaf39373bb7da7086107209238fa))

## [2.3.2](https://github.com/brombomb/swonal-ui/compare/v2.3.1...v2.3.2) (2026-11-28)


### Bug Fixes

* **daemon,server-app,kiosk:** real Tonal V1 arm-position scales, allowed position sets, one-arm alignment ([#25](https://github.com/brombomb/swonal-ui/issues/25)) ([c4783ad](https://github.com/brombomb/swonal-ui/commit/c4783ad893f1ea460f989a43c82451ff053305d7))

## [2.3.1](https://github.com/brombomb/swonal-ui/compare/v2.3.0...v2.3.1) (2026-11-28)


### Bug Fixes

* **scripts:** make ci-local.sh run the same checks as CI ([#44](https://github.com/brombomb/swonal-ui/issues/44)) ([7109ad0](https://github.com/brombomb/swonal-ui/commit/7109ad07e48257ced06e566bd8cc131887154df1))

## [2.3.0](https://github.com/brombomb/swonal-ui/compare/v2.2.0...v2.3.0) (2026-11-28)


### New Features

* **android:** optional screen sleep after inactivity ([#26](https://github.com/brombomb/swonal-ui/issues/26)) ([62fa37f](https://github.com/brombomb/swonal-ui/commit/62fa37f0495ef2772cf87dcc4b07fb2492348f29))
* **routines:** add Copy Block to the Kiosk and Companion routine builders ([#27](https://github.com/brombomb/swonal-ui/issues/27)) ([8d5604e](https://github.com/brombomb/swonal-ui/commit/8d5604eb1d0c267eeb6a7400014a8f0b7c990704))


### Bug Fixes

* **android:** only highlight the selected attachment button ([#28](https://github.com/brombomb/swonal-ui/issues/28)) ([60c2c24](https://github.com/brombomb/swonal-ui/commit/60c2c249451d9e480d5b51254e3002bc1a5b5402))

## [2.2.0](https://github.com/brombomb/swonal-ui/compare/v2.1.4...v2.2.0) (2026-11-28)


### New Features

* **android:** add an X close button to the routine builder's Select Exercise picker ([#29](https://github.com/brombomb/swonal-ui/issues/29)) ([0f86f43](https://github.com/brombomb/swonal-ui/commit/0f86f43349d6975a3a9a820be74c2bed55e3fd43))


### Bug Fixes

* **daemon:** arm buttons never toggle weight, both handle buttons do; disengage uncommanded hardware engage ([#20](https://github.com/brombomb/swonal-ui/issues/20)) ([3041789](https://github.com/brombomb/swonal-ui/commit/3041789306d560b6f071bc8099482268b3978d9b))
* **daemon:** start the target weight at the configured minimum, not 45 lb ([#23](https://github.com/brombomb/swonal-ui/issues/23)) ([0758304](https://github.com/brombomb/swonal-ui/commit/075830407e5689c1dd97fc43800d80f57583efbb))

## [2.1.4](https://github.com/brombomb/swonal-ui/compare/v2.1.3...v2.1.4) (2026-11-28)


### Bug Fixes

* **server-app:** save exercise notes on create and update ([95b7060](https://github.com/brombomb/swonal-ui/commit/95b70600fba52cacea33d81f5aa438d6e750954d))

## [2.1.3](https://github.com/brombomb/swonal-ui/compare/v2.1.2...v2.1.3) (2026-11-28)


### Bug Fixes

* **daemon,installer:** load config.yaml on Termux and warn when the motor is LAN-exposed ([4cc67f6](https://github.com/brombomb/swonal-ui/commit/4cc67f69aa340f89221b2db4978651081c4dbd80))
* **server-app:** run the seed script entry only when invoked directly ([36a9ebc](https://github.com/brombomb/swonal-ui/commit/36a9ebca0b1a2fc55a96c82cc120353e1709d301))

## [2.1.2](https://github.com/brombomb/swonal-ui/compare/v2.1.1...v2.1.2) (2026-11-26)


### Bug Fixes

* **installer:** replace /system/etc bind-mount with systemless Magisk DNS module to prevent SELinux Wi-Fi firmware denial ([#13](https://github.com/brombomb/swonal-ui/issues/13)) ([3df0c88](https://github.com/brombomb/swonal-ui/commit/3df0c885db13ac3bfdd13c46998078c5a45a6d10))

## [2.1.1](https://github.com/brombomb/swonal-ui/compare/v2.1.0...v2.1.1) (2026-11-26)


### Bug Fixes

* **server-app:** skip outbound Nostr relay sync in tests and bind ws to SimplePool module ([920188a](https://github.com/brombomb/swonal-ui/commit/920188a96330945ab92b906666cac6bc37679333))

## [2.1.0](https://github.com/brombomb/swonal-ui/compare/v2.0.2...v2.1.0) (2026-11-26)


### New Features

* add Smart Flex resistance mode across daemon, Kiosk, Companion, and MCP ([d9ca6d1](https://github.com/brombomb/swonal-ui/commit/d9ca6d1cb5d93db835b7faf4ef1c2510550bc856))
* **android:** add native History, Application Settings, and Admin screens (zero GeckoView warmup) ([ca636ab](https://github.com/brombomb/swonal-ui/commit/ca636ab6d9151323373e72dac96e83410043cf77))
* **kiosk:** add offline Vosk STT and opt-in on-device HTTPS (:53443) ([c471faf](https://github.com/brombomb/swonal-ui/commit/c471faffa2715374a60225c8b41914b1c8f01327))
* **kiosk:** bundle offline Vosk voice model in APK and make local motor daemon read-only ([50ae603](https://github.com/brombomb/swonal-ui/commit/50ae603be711a358fde1026aec76935ad80c3fd5))
* **kiosk:** convert History, App Settings, and Admin into full-screen native pages ([7e919b6](https://github.com/brombomb/swonal-ui/commit/7e919b62f6da74f67e4fb94f554db33f94e88bac))
* **kiosk:** embed profile prefs, diagnostics, sync, catalog, bug report & release check in full-page settings ([8c798f4](https://github.com/brombomb/swonal-ui/commit/8c798f42ef7f971866c9d68bfe870560b0131e49))
* **mcp:** add Streamable HTTP (2025-03-26) transport at /mcp alongside /mcp/sse ([7e76913](https://github.com/brombomb/swonal-ui/commit/7e76913c9e8870fd299ce6596992a94d065e36eb))


### Bug Fixes

* **ci,kiosk:** deduplicate release Discord webhooks and add GeckoView PromptDelegate for alert/confirm ([6f828d3](https://github.com/brombomb/swonal-ui/commit/6f828d3c811dc9f0cf12f13958792a0b014c01a1))
* **daemon:** allow safe Stock Tonal handoff when weight is off on stale serial FD and ensure overlay permission ([9564993](https://github.com/brombomb/swonal-ui/commit/95649930f78a20b3fa400ab9dbba37fb15ab0e46))
* **kiosk:** auto-normalize sync URL scheme and save SERVER_SYNC before Sync Now / Pull ([568b5ef](https://github.com/brombomb/swonal-ui/commit/568b5ef021397566598b61b189a262421afb2cab))
* **kiosk:** eliminate Light/Dark bottom-corner border artifacts, add fixed-height mode helper text, and keep Voice label static ([f67b5d5](https://github.com/brombomb/swonal-ui/commit/f67b5d54fe4e7bc417b0914252cc912b797a09df))
* **kiosk:** fix Swocial detach crash & immersive nav bar; add MCP info, HA/URL override, passcode lock, catalog search, and History streak/weekly volume ([bddf8e0](https://github.com/brombomb/swonal-ui/commit/bddf8e08736584fb115f6b2c55fad0b367240f1e))
* **kiosk:** green Voice On / muted mic icon when off, and launch Return-to-Swonal overlay on Stock Tonal switch ([1de6d1d](https://github.com/brombomb/swonal-ui/commit/1de6d1d8bc5ee0bc5e3e3f8959a2ee0d2d405416))
* **kiosk:** live-refresh Light/Dark theme canvas in AppSettingsDialog and restore Exercise Media URL editor ([4d160da](https://github.com/brombomb/swonal-ui/commit/4d160da8a5df8b5319a4944390074cf2acc08178))
* **kiosk:** remove API-23 translucent card elevation shadows, reorder mode pills, drop (+25%) badge & 'digital' ([3e06a98](https://github.com/brombomb/swonal-ui/commit/3e06a98c126565ae929dc0ba3dc1b6f8d984bf98))

## [2.0.2](https://github.com/brombomb/swonal-ui/compare/v2.0.1...v2.0.2) (2026-11-26)


### Bug Fixes

* **kiosk,scripts:** avoid Android 6 FileProvider fallback in updater, harden Magisk grant, and fix scrcpy auto-detect ([84f55b7](https://github.com/brombomb/swonal-ui/commit/84f55b7b9328a0bbb738ee88efd1706b685f6a97))
* **kiosk:** sync daemonConnected when local daemon connects to eliminate startup OFFLINE race ([45b2c8b](https://github.com/brombomb/swonal-ui/commit/45b2c8b24ec704c8c8e4ade74bcbcdbfc75dff15))

## [2.0.1](https://github.com/brombomb/swonal-ui/compare/v2.0.0...v2.0.1) (2026-11-26)


### Bug Fixes

* **daemon,installer:** support Termux Android 6 Python 3.8 and vendor patched swolectl ([#5](https://github.com/brombomb/swonal-ui/issues/5)) ([fb4c999](https://github.com/brombomb/swonal-ui/commit/fb4c999380903adb87fcf9d56456d584ec0a0414))

## [1.2.0](https://github.com/brombomb/swonal-ui/compare/v1.1.1...v1.2.0) (2026-11-23)


### New Features

* **android:** add in-app auto-updater with human-readable changelog ([#1](https://github.com/brombomb/swonal-ui/issues/1)) ([2bcca57](https://github.com/brombomb/swonal-ui/commit/2bcca574faf6eec8a97aa02ab3a693fd0bbaffff))

## [v1.2.0] - 2026-11-23
- **In-App Auto-Updater**: Automatically checks for new Swonal releases on startup and installs updates silently with a 1-tap root installer (blocked while weight is engaged for safety).
- **Human-Readable What's New**: View a concise changelog right on the Tonal screen before installing an update, or check anytime from Settings / Diagnostics.

## [v1.1.1] - 2026-11-22
- **Generic First-Run Defaults**: Removed personal host defaults from pre-built APKs and installer scripts for smooth first-time setup.
- **Hardened Docker Compose**: Closed unused ingress ports and bound mock daemon to loopback.
- **Safety & Security Docs**: Added motor safety warning, bug report template, and security reporting policy.

## [v1.1.0] - 2026-11-22
- **Routine Schedules**: Assign days of the week (`S M T W T F S`) to saved routines and launch today's workout in 1 tap from the main screen.
- **Free Lift Randomizer**: Tap the new dice (`🎲`) button in the Free Lift Catalog to pick a random movement.
- **Live Arm Sensors & Smart Handle Buttons**: Accurate Tonal V1 Height (`H 1–12`), Rotation (`R 1–3`), and Angle (`A 1–5`) tracking with color-coded Target / Left / Right rows, plus Smart Handle button weight toggle (`0x2003`).
- **Enhanced Motor Safety**: Automatic weight shutoff when switching workouts, on app disconnect, or after 45 seconds of cable inactivity, plus serialized motor commands and security hardening.
- **Compact Bottom Bar**: Hid the Spotify player for now while keeping the Tonal device volume slider front and center.

## [v1.0.0] - 2026-11-20
- Initial public release of `swonal-ui` for rooted Tonal V1 hardware.
