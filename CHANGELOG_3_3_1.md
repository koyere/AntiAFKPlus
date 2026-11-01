# AntiAFKPlus 3.3.1

A small update focused on a cleaner console. Updating is safe: no configuration changes are
required and the plugin behaves exactly as in 3.3.

## How to update

1. Stop the server.
2. Replace the old JAR with the 3.3.1 JAR.
3. Start the server.
4. Optional: to use the new option, add it to your `config.yml` (it is not added automatically).

## New

### Option to keep AFK state changes out of the console

```yaml
log-afk-state-changes: true   # set to false for a quieter console
```

With `false`, these lines are no longer written to the console:

- `X is now AFK (...)`
- `X returned from AFK (...)` / `X is no longer AFK (...)`
- `Warning sent to X: ...`

They are still shown while `debug: true`, which is useful when troubleshooting. AFK kicks are always
logged.

## Changes

- **No more duplicate lines.** A player who was already AFK no longer gets a second
  `is now AFK` line when the AFK action, an exempt world or a WorldGuard `afk-allowed` region marks
  them. A player marked by a `MARK_AFK_ONLY` stage no longer gets two lines when they come back.
- **Clearer log labels.** Lines now name the real cause instead of `manual (API)`:
  `/afk command`, `MARK_AFK_ONLY action`, `exempt world`, `afk-allowed region`,
  `pattern detection`, `autoclick detection`. `API` is only shown when another plugin used the API.
- The return line for manual AFK (and the other causes above) now shows how long the player was
  marked, like automatic AFK already did.

## Quick reference

| Option | Default |
|---|---|
| `log-afk-state-changes` | `true` |
