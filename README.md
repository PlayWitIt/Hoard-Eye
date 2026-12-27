# Hoard Eye

A client-side Fabric mod for Minecraft 1.21.11 that remembers what's in your containers and helps you find things.
It works on any server, because everything happens on your own game.

By **PlayWit Creations**. (Called Container Peek before 3.0.0: your saved containers and settings carry over by themselves.)

## Installing
1. Install [Fabric Loader](https://fabricmc.net/use/) for Minecraft **1.21.11**, plus
   [Fabric API](https://modrinth.com/mod/fabric-api).
2. Get `hoard-eye-<version>+1.21.11.jar` from the [Releases](https://github.com/PlayWitIt/Hoard-Eye/releases) page
   (or build it, see below), and put it in your `.minecraft/mods` folder. If you had Container Peek, remove its jar.

Works well with [Base Insurance](https://github.com/PlayWitIt/Base-Insurance) (rebuild materials are fetched from your
storage) and [Naughty or Nice](https://github.com/PlayWitIt/Naughty-or-Nice). All three share PlayWit Hub (Right
Shift on the title screen).

## Features
- **Look at a container** to see its name and contents next to your crosshair. Hoard Eye learns them when you open or place containers.
- **Storage Search** (default key **Y**) searches every item in every container you've opened, including shulkers stored in chests. You can sort it, filter it, and click a result to be walked there by waypoint markers that show through walls.
- **Fetch list:** add items with **+ Fetch**, and Hoard Eye plans a route through your containers (nearest first, no back-tracking). At each stop it shows what to take and highlights those slots.
- **Shulker box tooltips** show the contents as a 9×3 grid of icons.
- **Box manager:** middle-click a shulker box, press **G**, or click **Boxes…** in any chest, ender chest, barrel or your inventory. Every box in reach is on one screen, as large as your window has room for (with a lot of boxes they scroll rather than shrink), next to the container's loose items, your inventory, your armour and offhand, and the plan so far. It works like a chest screen: click, right-click, drag and Shift-click items between any of them (Ctrl-click moves every stack of an item, middle-click looks inside a bundle), and put them in the exact slots you want. Nothing happens on the server until you press **Confirm**. Then a bot takes each box out, does the work, and puts it back in the same slot, and everything ends up slot for slot as you left it on screen. **Ask first** adds a second look before it starts.
  - **Any amount:** click for a whole stack, right-click for half, scroll, or hover and type a number. Type 100 and it spreads across as many stacks and boxes as it takes, and leaves what you've already arranged alone.
  - **Armour and offhand:** hover something and press **W** to wear it or your swap-hands key (**F**) for the offhand; it trades places with what's there. Shift-click armour in a box to put it on if that slot is empty. What you take off can go straight into a box.
  - **Sets the box down anywhere you could:** on slabs, stairs, snow, carpet or grass, against a wall, under a ceiling, or on top of a chest. It avoids spots where the box would burn, fall out of reach or be taken by a hopper, and if there's no spot it says why.
  - **Put things in too:** Shift-click your own items to send them to the box you last touched (it's outlined). It works out whether to take or store first, so swaps with a full box or a full inventory work.
  - **Inside bundles:** click a bundle in a box or chest to look inside, and take any amount of anything in it. The rest stays in the bundle.
  - **Search** across every box, by name, enchantment or what's in a bundle; boxes that have it move to the front. **Sort** merges stacks and orders a box or chest. **Top up** fills your partial stacks. **Match** and **Put all** store items for you.
  - **Kits:** save a pick by name, then click it to top back up to those amounts. **Last** repeats your last pick.
  - **Checked at every step:** the bot never acts on a guess. The box comes out of the chest, is set down, opened, emptied, broken, picked up and put back, and each step starts only once the server has confirmed the one before: that the box is in your hand, that it really stands there, that its screen is open with its contents in, that every item landed where it should (it goes again from the server's copy if not), that nothing is left on the cursor and there's a free slot before it shuts the box, that the block is gone, that the very same box is back in your inventory, and that it's in its own slot again. It works at any ping and on a lagging server, and retries a refused click (opening the box, say) by itself.
  - **Speed** starts at twice what a very fast player could do by hand and has a slider in the panel. **Instant** drops the pauses between moves, so each step goes the moment the last is confirmed; it never skips a confirmation.
  - **You always know what it's doing:** a panel at the top of the screen names the step, says when it's waiting on the server or trying again, and counts the time the box is out of storage; quiet note-block sounds mark the box going out, the box open and ready, the box back with you, done, and trouble (they can be switched off in the settings).
  - **Safety:** **Guard** won't take a box out if someone is within 8 blocks or you're being hurt. While it runs it holds the controls, so a stray key can't drop the box in your hand or walk you away from it, and switching to another window doesn't pause the game with your box on the ground. If the server shuts the box or the chest half way, refuses a click or will not open the box where it stands, it carries on from what the server says is left. Press **G** (or Esc) to stop, and whatever is out comes back; press G again to take over at once. It walks back to a box you were knocked away from, picks up a box someone else broke, names whoever picks it up first, and tells you exactly where a box is if it can't get it back.
  - **Grab box:** looking through a shulker on the ground? The button, or **G**, closes it, breaks it and puts it in your inventory. It refuses if you've got no free slot, so a box is never left lying there.
- **Remembers through anti-xray:** servers that hide chests as stone until you're close don't make it forget your storage.
  A container is only forgotten when it's really gone: you see its spot empty up close, the server says it broke, or you
  look right at it and it isn't there. Servers that hide chests you can't see (anti-ESP) don't wipe your storage either,
  and a server menu that pops up instead of a chest is never saved as that chest.
- **Detailed settings** (Mod Menu or a key you bind): the label's look and position, which container types get labels, the locator, and your saved data.

**PlayWit Hub:** press **Right Shift** on the title screen, the server or world list, or the pause menu, or click
**PlayWit Hub** at the top of each PlayWit mod's settings (from Mod Menu or in game). Without Mod Menu there's also a
**PlayWit Hub** button at the top left of the title screen. It isn't a list of every mod (that's Mod Menu); it shows the main switches of every PlayWit mod you have (Naughty or Nice,
Base Insurance, Hoard Eye), so you can turn something off before you join a world, and opens each one's full settings.
Its **Backups** page saves everything the mods keep, and can keep a copy off the computer: in a folder you pick (one
that Google Drive, OneDrive or Dropbox syncs puts it in the cloud), or uploaded to **Google Drive** or **OneDrive**
after you connect them. One goes every day you play; on a new computer, connect the same place and restore from it.

## Building
Requires JDK 21. Run `./gradlew build`; the jar goes to `build/libs/`.
`./gradlew runSelfTest` runs a scripted in-game test that saves screenshots to `run/screenshots/`.
`./gradlew runGrabTest` runs the box picker through the game's real input handlers; add `-PgrabServer=host:port` to run it on a server you're an operator on, or `-PgrabOnly=AK,AE` to run just those tests.
