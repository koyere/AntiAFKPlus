# AntiAFKPlus 3.3.2

Fixes an AFK bypass where mobs pushing a player kept them active, a duplicated AFK chat message
and the AFK time shown in holograms. Adds an optional title when a player goes AFK and console
warnings for old settings after an upgrade. Updating is safe: no configuration changes are required.

## How to update

1. Stop the server.
2. Replace the old JAR with the 3.3.2 JAR.
3. Start the server.
4. Optional: to change the new options, add them to your `config.yml` (they are not added
   automatically; without them the defaults below apply). To customize the new title texts,
   add `auto-afk-title` and `auto-afk-subtitle` under `messages:` in your
   `languages/<lang>.yml`; existing language files are not updated automatically.

## New

### Title when a player goes AFK

Until now only `/afk` showed an on-screen title. A title can now also be shown when the plugin
marks a player AFK (inactivity, pattern detection, AFK action, exempt world or region).

```yaml
auto-afk-titles: false   # set to true to show it
```

- Shown once, when the player becomes AFK. `/afk` keeps its own titles (`afk-command-titles`).
- Texts: `auto-afk-title` and `auto-afk-subtitle` in `languages/<lang>.yml`. Leave both empty
  to send nothing.

## Fixed

### Duplicated "is now AFK" message

With `afk-action: MARK_AFK_ONLY`, `exempt-worlds` or WorldGuard `afk-allowed` regions, a player
was announced in chat twice: once when detected and again a few seconds later when the action
marked them. The message is now sent only when the player actually becomes AFK.

### AFK time in holograms

The `{time}` in the AFK hologram always showed `0s` for players who used `/afk`. It now counts
from the moment they went AFK, whatever the cause.

### Mob-crowd AFK bypass (chicken pens and similar)

A player standing among many mobs is constantly pushed around by them. Those pushes counted as
movement, so the player never went AFK. Now, when enough mobs are touching a player who is not
moving the camera (and, on 1.21.3+, not pressing any movement key), those pushes are ignored. The
normal AFK timer and pattern detection then work as for a player standing still.

```yaml
movement-detection-settings:
  mob-push-min-entities: 3   # mobs touching the player; 0 = off
```

- Camera movement, jumping, chat, commands and any other activity still count as usual.
- Not applied in water, while swimming, gliding, flying or riding, so AFK pool and mount
  detection are unchanged.
- Values of 1 are raised to 2. Set `0` to restore the previous behaviour.

## Changes

- **Upgrade warnings.** On startup the console now lists old 2.x settings that are still in
  `config.yml` but are ignored (`enhanced-detection`, root `autoclick-detection`,
  `autoclick-detection-settings`, `migration-info`, `compatibility`, `technical`) and warns if an
  old `messages.yml` is still present. Nothing is changed or deleted; the warnings stop once you
  remove those keys or files. After an update, the console also notes that new options are not
  added to `config.yml` automatically.

## Quick reference

| Option | Default |
|---|---|
| `movement-detection-settings.mob-push-min-entities` | `3` |
| `auto-afk-titles` | `false` |
