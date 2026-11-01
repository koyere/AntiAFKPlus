# AntiAFKPlus 3.3

Updating is safe: no configuration changes are required. Every new option is either off by default
or keeps the previous behavior.

## How to update

1. Stop the server.
2. Replace the old JAR with the 3.3 JAR.
3. Start the server. Use a full restart, not `/reload` or a plugin manager.
4. Optional: new options are **not** added to your existing `config.yml` automatically. Copy the ones
   you want from the sections below, or rename your `config.yml` so a fresh, fully commented one is
   generated, and move your settings over.

## New features

### Staged AFK actions

Instead of a single AFK action, you can define a timeline: warn first, act later.

```yaml
afk-action:
  stages:
    - after-seconds: 300
      message: "&eYou look AFK. You will be moved to spawn in 5 minutes."
    - after-seconds: 600
      type: "COMMAND"
      command: "spawn {player}"
    - after-seconds: 1200
      type: "TRANSFER_SERVER"
      server: "lobby"
      warnings: [60, 30, 10]
      warning-message: "&cMoving you to the lobby in {seconds}s"
```

- `after-seconds` counts from the player's last activity. Any activity restarts the timeline.
- Each stage runs once per AFK session, in time order.
- A stage without `type` only sends its message and runs its commands. It never kicks.
- `MARK_AFK_ONLY` flags the player as AFK and the timeline continues.
- `warnings` adds a countdown before that specific stage.
- `permission: "node"` limits a stage to players with that permission. `"!node"` limits it to
  players without it. This lets one timeline treat ranks differently.
- Placeholders: `{player}`, `{uuid}`, `{world}`. `executeAfter` is accepted as an alias for
  `after-seconds`.
- While `stages` has entries, `afk-action.type` is ignored.
- When pattern detection catches a player (AFK pool and similar), the last stage that applies to
  that player runs.
- Each stage fires `PlayerAFKKickEvent`, so other plugins can cancel it.

Optional settings:

```yaml
afk-action:
  stage-settings:
    independent-timing: true      # true: stages run on idle time only.
                                  # false: stages start once default-afk-time flags the player.
    keep-default-warnings: false  # true: also show the global afk-warnings countdown.
```

### Let a rank use AFK pools

Two permissions change how pattern detection (AFK pools, water circles, confined spaces) treats a
player. Both default to `false`.

| Permission | Effect |
|---|---|
| `antiafkplus.patterns.markonly` | The player is detected and shown as AFK, but no AFK action or stage runs. Use this for ranks allowed to idle in AFK pools. |
| `antiafkplus.bypass.patterns` | The player is never analyzed. In an AFK pool they will appear active. This permission existed before but had no effect. |

### Ignore AFK players when skipping the night

```yaml
ignore-afk-players-for-sleep: true   # default: false
```

AFK players stop counting toward the players needed to skip the night, including the
`playersSleepingPercentage` gamerule. They count again as soon as they are active. At least one player
must still be in bed. Players already excluded by another plugin (vanish, EssentialsX) are left as
they are. Works on Folia.

### WorldGuard region flags

The `afk-allowed`, `afk-timeout` and `afk-rewards` flags documented in `config.yml` are now actually
registered. Set `integrations.worldguard.enabled: true` and restart the server, then:

```
/region flag <region> afk-allowed allow   # AFK is fine here, no action is taken
/region flag <region> afk-timeout 900     # AFK timeout for this region (overrides other timeouts)
/region flag <region> afk-rewards deny    # no AFK rewards in this region
```

A flag you do not set has no effect.

### Global server transfer action

```yaml
afk-action:
  type: "TRANSFER_SERVER"
  server: "lobby"
```

Previously this only worked inside zones.

### Option to hide the /afk title

```yaml
afk-command-titles: true   # set to false to keep only the chat message
```

## Changes

- Players already flagged AFK by pattern detection are no longer re-analyzed while they stay AFK.
  This stops repeated staff alerts while someone sits in an AFK pool.
- `auto-detect-language` now defaults to `false` on new installs, so `default-language` applies to
  everything, including placeholders. Existing configs keep their value. The console shows the
  active language mode on startup.
- The configuration check now recognizes every AFK action and warns when a required field is missing
  (empty command, invalid game mode, missing server).
- Language files with YAML errors now show the file, the line and how to fix it. The broken language
  is skipped instead of showing empty `[key]` messages.
- The GUI language selector also lists custom language files.
- When `zone-management` falls back to the first zone because no WorldGuard region matched, the
  console now says so once.
- The `internationalization` section of `config.yml` is now fully documented.

## Bug fixes

- Players in an AFK pool switched back to "active" shortly after being detected, and the AFK action
  could run again on every detection.
- Edited language files needed two `/afkplus reload` runs to take effect.
- `default-language` was ignored by `%antiafkplus_status%` and `/afk status`.
- A false `Unknown afk-action.type: 'COMMAND'` warning appeared for valid `COMMAND`, `GAMEMODE` and
  `TRANSFER_SERVER` actions.
- The GUI "Debug Mode" toggle showed the wrong state and could not be turned off.
- Clearing all four `/afk` title texts still sent an empty title to the player.

## Quick reference

New config options (all optional):

| Option | Default |
|---|---|
| `afk-action.stages` | not set |
| `afk-action.stage-settings.independent-timing` | `true` |
| `afk-action.stage-settings.keep-default-warnings` | `false` |
| `afk-action.server` | not set |
| `afk-command-titles` | `true` |
| `ignore-afk-players-for-sleep` | `false` |

New permissions: `antiafkplus.patterns.markonly` (new), `antiafkplus.bypass.patterns` (now works).
