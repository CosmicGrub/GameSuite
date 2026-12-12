# Cloud job 23: test-gap scan
Status: DONE (all newest game packages now have tests; wave-3 unchanged at 32dd2ef)
- Job 22 considered and skipped (2026-11-28): every stale ws-* branch has only device, registration, owner or compile-dependent items left.
- Scan: file-level scan of games/* in wave-3. The newest packages (bumprun, egggarden, drawguess, echopads, blackjack, darts, chinesecheckers) already have tests. Only pure-logic gap found: cards/CardScale.kt.
- Done: app/src/test/java/com/gamesuite/games/cards/CardScaleTest.kt (7 tests: ceiling curve, 840dp cap, inverse mapping, clamping).
- Second pass (2026-11-28): added cards/DeckTest.kt (8 tests: Deck.fresh52/shuffled52, Rank/Suit, Card.label, toVisual). BbMap is covered by BbMapsTest; BbStore (DataStore), Card3D (graphicsLayer modifiers), CardSounds are Android-bound, not pure logic -> skipped.
- Open: BbModel/BbWaves indirect coverage not individually verified; remaining newest packages already have tests. Consider DONE next run unless wave-3 adds new packages.
- Unverified: no Android SDK in the cloud, tests (CardScaleTest, DeckTest) NOT compiled or run. Expected values hand-computed from the formula. Counts only at the local gate.
- Third pass (2026-11-28): re-scanned gemcascade, piedetective, liferoad, propertytycoon, territorywars, flickrink, sweettrail, stackzoo, findit, slideclimb, botbastion, egggarden, bumprun: every package has a test dir. No further pure-logic gaps found. Marked DONE. Tests still unverified (no Android SDK in cloud).
- Verified (2026-12-12): cloud now has JDK 17, Android SDK 34, NDK 28.2.13676358, cargo-ndk 4.1.2. `./gradlew :app:testDebugUnitTest --tests "com.gamesuite.games.cards*"` -> CardScaleTest 7/7, DeckTest 8/8, 0 failures. Verified in the cloud only; the local gate still runs the full suite.
