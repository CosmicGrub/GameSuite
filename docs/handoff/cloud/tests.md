# Cloud job 23: test-gap scan
Status: IN PROGRESS (first pass; not DONE so later runs can continue)
- Job 22 considered and skipped (2026-11-28): every stale ws-* branch has only device, registration, owner or compile-dependent items left.
- Scan: file-level scan of games/* in wave-3. The newest packages (bumprun, egggarden, drawguess, echopads, blackjack, darts, chinesecheckers) already have tests. Only pure-logic gap found: cards/CardScale.kt.
- Done: app/src/test/java/com/gamesuite/games/cards/CardScaleTest.kt (7 tests: ceiling curve, 840dp cap, inverse mapping, clamping).
- Second pass (2026-11-28): added cards/DeckTest.kt (8 tests: Deck.fresh52/shuffled52, Rank/Suit, Card.label, toVisual). BbMap is covered by BbMapsTest; BbStore (DataStore), Card3D (graphicsLayer modifiers), CardSounds are Android-bound, not pure logic -> skipped.
- Open: BbModel/BbWaves indirect coverage not individually verified; remaining newest packages already have tests. Consider DONE next run unless wave-3 adds new packages.
- Unverified: no Android SDK in the cloud, tests (CardScaleTest, DeckTest) NOT compiled or run. Expected values hand-computed from the formula. Counts only at the local gate.
