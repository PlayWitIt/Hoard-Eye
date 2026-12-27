# Handoff: box manager rework (branch `box-manager-4`)

Delete this file before merging.

## What was asked for
- The bot must be able to set a box down anywhere it could be placed by hand (slab, stair, snow layer, wall and so on). "No spot" when there is one is the main bug.
- Everything available shown at once. No arrows or tabs to page through boxes.
- Armour and offhand can be set before confirming.
- It is all about saving time: full control, and the best UI/UX possible.

## State
**Never compiled against Minecraft, never run.** The build sites were blocked where this was written. The mod's own symbols resolve; Minecraft API names in the new code are unchecked.

First: `./gradlew build`, fix what it finds, then `./gradlew runGrabTest`.

### Done, untested
- `BoxPlace.java` (new): raycasts to every visible block face in reach and asks `ItemPlacementContext` what a click there does. Checks room for the lid, that the drop is safe (lava, fire, cactus, hoppers, portals, void) and that it can be fetched. Crouches against blocks that use clicks.
- `BoxGrab.java`: uses `BoxPlace`, up to 8 spots, then one more round crouching. New `CROUCH` stage and `UNEQUIP` step. `startQueue(client, plan, pins, takeOff)`: `pins` may include armour (36-39) and offhand (40), and `takeOff` lists gear slots to empty first. `dressAgain` puts gear back on when a run is cut short.
- `BoxSim.java`: `simulate` and `inventoryAfter` start from an `ItemStack[]`.
- `BoxPicker.java`: items compared by components, not name (differently enchanted items used to count as the same). Still the old screen; it passes no gear to the bot yet.
- Tests N and AI adjusted, as chest tops and carpet are now valid places.

### To do
1. **New screen in `BoxPicker.java`** (not started):
   - Every box as a 9x3 card in a scaled grid, with the container's loose items as a card too. Use the largest whole-pixel scale at which everything fits; scroll only when it can't.
   - Fixed side panel: armour and offhand slots, inventory, tools, kits, the live plan, Confirm. No "More" page.
   - Gear slots follow the game's own rules: use the `playerScreenHandler` slot's `canInsert`, `canTakeItems` (curse of binding) and `getMaxItemCount`.
   - Shift-click on armour fills an empty armour slot. One key to wear and one for offhand, each swapping with what's there.
   - Gear going into a box has to be listed in `takeOff` and counted in that box's deposits.
   - Search always visible, boxes with matches first.
   - The plan is always on screen, so make the second confirm dialog optional and off by default.
   - Typing or scrolling an amount must not wipe a manual arrangement. `sync()` does that today.
   - Say why there's no spot, using `BoxPlace.why()` and the `hoardeye.grab.why.*` strings.
2. **Tests**: slab, stair, snow layer, wall, ceiling, chest top; armour and offhand on, off and swapped with a box; all boxes visible at once. AE (pages), X (slider position) and AK (confirm dialog) depend on the old layout.
3. README and version number.

### Worth checking closely
- `BoxPlace.any` runs every 10 frames while the screen is open: check its cost where there is no spot at all.
- Crouched placement against a chest on a real server: the crouch must arrive before the click.
- Placement in water ranks last but is allowed.
