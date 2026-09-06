# AntiAFKPlus v3.2.1 — Changelog

## 🐛 Bug Fixes

- **`permission-times` now works.** Per-rank AFK times were ignored entirely — every player fell back to `default-afk-time` regardless of their rank. This affected every config (the shipped format and hand-written nested layouts alike), because dotted keys are stored as nested sections and were not being read back. Permission times are now parsed correctly, and when a player matches several ranks the longest time is used. Both layouts below are valid and equivalent:
  ```yaml
  permission-times:
    "antiafkplus.time.vip": 120     # flat
  # --- or ---
  permission-times:
    antiafkplus:
      time:
        vip: 120                    # nested
  ```

- **`afk-action` no longer stops working after a while.** With actions like `COMMAND` or `TELEPORT`, the AFK action could silently stop firing server-wide after some uptime (players still showed AFK particles but nothing happened), and only came back after a restart. A failure while running the action for a single player could halt the whole AFK check loop. The loop is now isolated per player and command failures are logged instead of breaking everything, so one bad case can't take the system down.

- **Small AFK pools could block detection indefinitely.** A player sitting in a compact water pool (e.g. a 3x3 with a solid center block) could go undetected forever. The water current bouncing the player off the pool's corners was mistaken for real keyboard input, which kept resetting the anti-bypass system's "player is active" window and stopped it from ever analyzing the player's movement pattern. That water-bounce signal is no longer treated as manual input, so pattern detection now runs and catches these pools as intended.

- **Pattern violations could get stuck and never reach the kick threshold.** Even after the fix above, a player idling in water could still bob up and down while technically staying "on the ground" (standing on the pool floor or a center block). That bobbing was mistaken for a real jump, which reset the same "player is active" window and kept knocking the violation count back down before it could reach the configured threshold. Vertical water bobbing is no longer counted as a jump, so violations can now build up properly and trigger the configured AFK action.

> No configuration changes are required. Existing `permission-times` will start working after the update.

## 🔧 How to Update

1. Stop the server.
2. Replace the JAR with `AntiAFKPlus-3.2.1.jar`.
3. Start the server.
