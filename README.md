# CustomiZer-Geyser on Pterodactyl

Install this extension when Geyser-Spigot and CustomiZer run inside the **same Paper server process**. One CustomiZer entity definition supplies both editions. Paper owns the mob, hitbox, interactions, targeting, drops and persistence. Java uses its ItemDisplay rig. Bedrock uses a registered client entity with geometry and animation data from the same model.

**Download:** [latest release](https://github.com/CustomiZerMC/CutomiZer-Geyser/releases/latest) (`CustomiZer-Geyser.jar`). Needs CustomiZer 1.2 or newer and Geyser-Spigot 2.12.1 or 2.13. This extension is only for animated entities: CustomiZer's Bedrock items, blocks, armor and GUIs work without it. On a Velocity network, the [CZNetworkVelocity](https://github.com/CustomiZerMC/CZNetworkVelocity) add-on installs CustomiZer's Bedrock packs into Geyser-Velocity; this extension is not needed on the proxy for those.

## Install

1. Stop the server in Pterodactyl. Place `CustomiZer.jar`, PacketEvents and Geyser-Spigot in `/home/container/plugins/`. Keep Floodgate installed if your Geyser authentication mode uses it. The plugin builds against Paper 1.21.8 and Java 21. For a 1.21.x backend with Geyser 2.12.1 build 1308, install a ViaVersion build that lets the backend accept Geyser's Java protocol. Confirm that a Bedrock player can join the ordinary server first. [Geyser Paper setup](https://geysermc.org/wiki/geyser/setup/?host=self&platform=paper)
2. Upload the extension to **`/home/container/plugins/Geyser-Spigot/extensions/CustomiZer-Geyser.jar`**. Geyser loads the root `extension.yml` from this JAR. Start Paper. A first startup can report a missing entity pack while the plugin creates its example files. Use Geyser's `gameplay.enable-custom-content: true` and `gameplay.force-resource-packs: true`. The supported installation requires clients to load the offered pack. The API identifies the packs offered to a connection and exposes no per-pack acceptance callback in the targeted version. [Geyser extension installation](https://geysermc.org/wiki/geyser/extensions/)
3. Use the current pack-local layout in the Paper plugin data directory: put your models in the enabled content pack's `models/` folder (nested folders are supported), and its entity YAML definitions in `entities/`. In `pack.yml`, use `schema-version: 1`, a unique `id`, and `settings.entity-sources: true`. For the bundled Pokemon pack, these are `/home/container/plugins/CustomiZer/packs/pokemon_gui/models/` (including `moves/` and `healing/`) and `/home/container/plugins/CustomiZer/packs/pokemon_gui/entities/`. Existing bundled models do not need to be copied or moved. The historical global `entities/models/` and legacy entity YAML sources remain supported for compatibility; do not duplicate IDs across both layouts. Run `/cz entity reload`, wait for success, then run **`/zpack geyser`**. Check `/cz entity bedrock status` for export time, pack UUID and skipped definitions. For Java players, rebuild and offer the Java pack with `/cz entity pack`.

   The Geyser extension does not scan either source directory. The Paper plugin compiles the active content catalog into the generated Bedrock entity pack, and the extension reads its `customizer/entities.properties` index at startup.

4. Copy **`/home/container/plugins/CustomiZer/import_export/geyser_output/customizer_entities.mcpack`** to **`/home/container/plugins/Geyser-Spigot/packs/customizer_entities.mcpack`**. Keep this filename. Copy the loose file intact. If downloading `all_mcpacks.zip` from the panel, **extract the outer ZIP first** and install one copy of the inner `customizer_entities.mcpack`. The other inner packs are for your configured item, block, armor and GUI content. Entity registration reads the index inside the entity pack. There is no entity mapping file to copy. The export writes inside the CustomiZer data directory. Administrators control deployment to Geyser.
5. Restart the Paper server after installing or changing the extension or pack. Look for `Registered N CustomiZer entity types from customizer_entities.mcpack`. Geyser registers types and properties at startup. Existing sessions receive the new pack on reconnection. Either plugin may initialize first because registration reads the installed pack and spawn-time lookup uses the local bridge. [Geyser custom entity lifecycle](https://geysermc.org/wiki/geyser/custom-entities/)
6. Run `/cz entity bedrock status`. Compare the count and the missing, obsolete and changed lists against your definitions. Connect a Java player with the Java pack and a Bedrock player through Geyser. Spawn the bundled `/cz entity spawn sentinel`, or your configured `/cz entity spawn frost_dragon`. Use the returned instance UUID with `/cz entity animation play <instanceId> attack`. Right-click the sentinel on both clients to exercise the salute. For a walking check, choose a mobile definition with a walk clip and move its target. Run `/cz entity remove <instanceId>` and confirm removal for both players. Spawn an ordinary mob of the same base type and verify its vanilla appearance.

## Example with two husks

Keep the bundled sentinel definition. In an enabled entity-source pack, add the following as a separate entity YAML file under its entities/ directory (for the historical layout, add the same definition under the existing entities mapping). Both use a husk. The second definition has its own identifier, scale and attack playback speed. The bundled sentinel has idle, attack and salute clips. Map walking to a real walk clip when importing a mobile model.

```yaml
  frost_guard:
    display-name: "<aqua>Frost Guard"
    base-entity: HUSK
    model: {id: sentinel, scale: 1.5}
    behavior: {type: HOSTILE, aggressive: true}
    animations:
      strike: {name: attack, speed: 1.5, loop: false}
    triggers: {ON_ATTACK: strike, ON_INTERACT: salute}
    persistence: {enabled: true}
```

The resulting Bedrock IDs are `customizer:sentinel` and `customizer:frost_guard`. Spawn, edit, remove and animate both through the existing `/cz entity` commands. [Entity definitions, commands and Java API](https://github.com/CustomiZerMC/CustomiZerMC-Plugin/blob/main/docs/entity-engine.md)

## How the integration works

- **Export.** The export worker reads the Entity Engine's immutable catalog. It restores each normalized part's rig coordinates and reuses the furniture and armor exporter's cube conversion, per-face UV handling, texture atlas, manifest and pack bundling. Each definition gets geometry, a PNG atlas, clip data, controllers and a client entity file. Definitions sharing a rig reuse its baked mesh during the export. An invalid definition is identified in the export log and index.
- **Registration.** At startup the extension validates the installed index and required entries, then registers the Bedrock identifier and an integer playback property through Geyser's public API. A SHA-256 fingerprint covers the compiled model, assets, animation mappings and visual placement. A different installed fingerprint makes new spawns fall back to their vanilla base until export, deployment and restart.
- **Identity.** Paper publishes snapshots keyed by the underlying mob UUID when it attaches a rig or before a player begins tracking a tagged mob. Two local JMX Standard MBeans exchange strings and integers using the JVM platform MBean server. This requires neither a network listener nor shared plugin classloaders. The Geyser spawn event checks the UUID, vanilla base, model and revision, selects the definition for that connection, and applies the current state before spawning.
- **Playback.** The existing Paper controller resolves movement, combat, interaction, death and manual animation priorities. Accepted state changes update one Molang integer, including a repeat bit for consecutive plays of the same clip. The extension schedules public entity-cache lookups for tracking Bedrock connections and checks both UUID and definition before updating a property. Bedrock evaluates position, rotation and scale keys locally, with speed, looping, hold and transition data. Movement, visibility, targeting and interaction packets continue to identify the original server mob.
- **Cleanup.** Chunk unload and removal discard Paper identity snapshots. Chunk restoration reuses the persistent mob UUID. Geyser retains each connection's entity lifecycle and removes its entity with the Java base. Disconnect drops the connection from extension tracking. Shutdown clears the local bridge endpoints. Geyser's extension config is `extensions/customizerentities/config.properties` under its data folder. Set `enabled=false` and restart to disable this integration.

## Geyser on another host

The usual setup is Geyser-Spigot in the same Paper server. If Geyser runs elsewhere, the extension can still keep CustomiZer's Bedrock files up to date:

- **Files.** Serve `plugins/CustomiZer/import_export/geyser_output/` from an HTTPS directory (allow GET for `.customizer-managed.properties`, the generated `.mcpack` files, `customizer_items_*.json` and `customizer_blocks_combined.json`; no redirects, no index caching). On the Geyser host set `remote-url=https://…/` in `extensions/customizerentities/config.properties`, and `CUSTOMIZER_SYNC_TOKEN` in Geyser's environment if the origin needs a bearer token. The extension polls every 30 seconds, checks the index and SHA-256 hashes, installs changed files and never overwrites files edited locally. Restart Geyser once after the first install; later texture-only changes need a client reconnect. Clear `remote-url` and restart to stop.
- **Sessions.** For one Paper backend paired with one Geyser, set the same `CUSTOMIZER_SESSION_PORT` and `CUSTOMIZER_SESSION_KEY` (a random secret of 32+ characters) in both processes. Geyser listens on 127.0.0.1 and Paper connects to 127.0.0.1; across machines, use an authenticated SSH tunnel. Never expose this port directly. Leave both unset when Geyser runs in the same server.

## Troubleshooting

| Symptom | Check |
| --- | --- |
| Extension absent | Verify the exact extension path above, Java 21 and Geyser version. Check the Geyser startup log and `/cz entity bedrock status`. A local bridge requires Geyser-Spigot and CustomiZer in the same JVM. |
| Zero registered types or missing pack | Inspect the installed filename and ensure the archive contains root `manifest.json` and `customizer/entities.properties`. Compare the exported pack UUID and installed UUID reported by status. Restart and reconnect. |
| Custom instance looks vanilla | Check its definition ID, selected rig, installed revision and Geyser's pack configuration. A plain vanilla mob should stay vanilla. A runtime override to a different rig currently falls back to vanilla on Bedrock. |
| Missing animation | Run `/cz entity animation list <entityId>`. Check that the alias references a clip in the imported model. Exercise both manual playback and the configured trigger. Inspect the Bedrock content log for geometry, animation and Molang errors. |
| Geometry or texture missing | Use cuboids, a valid hierarchy, numeric keys and local or embedded PNGs. Bake Java parent geometry and provide explicit face UVs. Inspect the skipped-definition message from the last export. |
| Changes after reload | Rebuild and copy the entity pack, then restart and reconnect after changes to geometry, identifiers, placement or playback mappings. AI-only changes use the normal Paper reload. |
| Clients cannot join | Check Geyser/Floodgate authentication, protocol compatibility, port allocation and the installation's existing ViaVersion setup independently of the entity pack. |

## Compatibility and verification

The extension builds against the experimental **Geyser API 2.12.1** on Java 21 and runs on Geyser 2.12.1 and 2.13. The build pins the API snapshot used for verification. Version 1.0.0 was checked on Paper 26.2 with Geyser-Spigot 2.13.0-b1357: the extension enabled, registered all 13 CustomiZer entity types and `/cz entity bedrock status` reported nothing missing or changed. Earlier builds listened to `GeyserLoadResourcePacksEvent`, which Geyser 2.13 removed, and stopped Geyser from loading; startup pack handling now uses `GeyserDefineResourcePacksEvent`. Geyser's official 2.12.1 build 1308 standalone loader accepted the extension and registered two definitions from the pack produced by the Paper exporter. The tests cover pack content, per-instance spawn selection, initial and repeated animation events, isolation from vanilla spawns and stale revisions, disconnect/reconnect, and Paper chunk restoration. The integration is intended for Geyser-Spigot in the same Paper JVM. A separate proxy or standalone process lacks a bridge to the plugin. [Geyser API documentation](https://geysermc.org/wiki/geyser/custom-entities/)

Clients entering tracking range partway through a clip start that clip locally from its beginning. Bedrock death visuals end when Geyser removes the underlying Java entity. Per-instance alternate rigs require their own exported definition for Bedrock. The existing Java in-game rig preview uses ItemDisplays. Visual alignment, animation timing, client interaction and production throughput still require a real Java/Bedrock multiplayer acceptance run. The tests establish no player or entity capacity limit.

Build this standalone extension with Java 21 and mvn -B clean verify. The output is extension/target/CustomiZer-Geyser.jar. The Paper plugin is maintained separately at https://github.com/CustomiZerMC/CustomiZerMC-Plugin.


## Source provenance
Synchronized with CustomiZerMC/CustomiZerMC-Plugin commit 5ce0fa55 (the `CustomiZer-Geyser` module and the `fr.elias.customiZer.api.bedrock` package of `customizer-api`). The bridge classes (`EntityBridge`, `ManagedBedrockFiles`, `SessionLink`) are the shared protocol with the Paper plugin; keep them identical to the plugin's copy when changing the bridge.
