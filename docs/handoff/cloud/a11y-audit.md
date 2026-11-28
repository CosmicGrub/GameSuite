# Cloud job 21: a11y audit
Status: DONE (audit of all current screens complete; open items below need owner decisions, not more cloud work)
- Done: docs/audit/09-a11y-new-games.md; fix for Bot Bastion node tap box under 48 dp (BbTapTarget.kt, BotBastionScreen.kt); BotBastionA11yTest.
- Open: Skiff buy-button contrast (4.25:1) is below AA 4.5; test floor is 4.0 so it passes; owner picks colour then raise floor. Gem Cascade 9-10 col cell size. Other new games have no screens yet.
- Unverified: No Android SDK in the cloud; nothing compiled or run. All tests unverified until the local gate.
- Second pass (2026-11-28): added Slide and Climb section to the audit doc (no findings). wave-3 has not moved, no new screens.
- Third pass (2026-11-28): wave-3 unchanged (32dd2ef), no new screens to audit; marked DONE so the cloud lane moves to job 23.
