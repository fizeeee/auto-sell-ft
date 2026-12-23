<div align="center">

<h1>SellHelper</h1>
<hr>

**Client-side Fabric mod that automates selling items on the FunTime auction (`/ah`)**

![Minecraft](https://img.shields.io/badge/MINECRAFT-1.21.4-62B47A?style=flat-square&logo=minecraft&logoColor=white)
![Fabric](https://img.shields.io/badge/FABRIC_LOADER-0.18.4-DBD0B4?style=flat-square)
![Java](https://img.shields.io/badge/JAVA-21-ED8B00?style=flat-square&logo=openjdk&logoColor=white)
![License](https://img.shields.io/github/license/fizeeee/auto-sell-ft?style=flat-square)

[Source](https://github.com/fizeeee/auto-sell-ft) · [Build](#build) · [License](#license)

</div>

> [!NOTE]
> Modernized fork of `hhhhhffd/auto-sell-ft`. Added **Anti-AFK automation** and a set of stability fixes.

## What it is

SellHelper automates the manual routine of listing items on the FunTime server auction. It finds the configured item, splits the stack to the chosen amount, runs `/ah sell <price>` until the server reports the storage is full, then waits and re-lists with `/ah resell`. It was written against the FunTime server's chat messages and GUI layout.

If the server reports that commands are unavailable in AFK mode (`Данная команда недоступна в режиме AFK`), the mod automatically closes any open screen, walks forward ~2 blocks, walks back ~2 blocks, and then repeats the interrupted action (`/ah sell` or `/ah resell`).

## Features

- Commands to set the item, amount and price from in-game.
- A **SellHelper Toggle** key (under Controls) with a green `SellHelper Active` indicator beside the crosshair.
- Two resell modes: direct `/ah resell`, or an emulated GUI click-through (slot 46 → confirm slot 52).
- **Anti-AFK automation**: on `Данная команда недоступна в режиме AFK`, walks ~2 blocks forward and ~2 blocks back, then retries the interrupted `/ah sell` / `/ah resell`.
- **Interrupted action retry**: remembers whether selling or reselling was interrupted by AFK and resumes it immediately after returning.
- **Timer & state safety**: cancels pending sell cooldowns during AFK or AH-full failback, prevents `cycleRunning` deadlocks, pauses GUI/inventory actions while walking.
- Case-insensitive, Cyrillic-safe chat matching for AFK, AH-full and purchase messages.
- Desktop system notification when all configured items are sold (runs on a separate thread so it doesn't block scheduling).
- Settings saved to `config/sellhelper.json`.

## Requirements

| Part | Version |
| --- | --- |
| Minecraft | 1.21.4 |
| Fabric Loader | 0.18.4+ |
| Fabric API | 0.119.4+1.21.4 |
| Java | 21+ |

## Install

Build the mod (see [Build](#build)) and put the resulting `sellhelper-1.0.0.jar` into `mods/`.

## Usage

| Command | Description |
| --- | --- |
| `/sellhelper set_item` | remember the held item and its count as `amount` |
| `/sellhelper set_item <count>` | remember the held item with a given count |
| `/sellhelper set_price <price>` | set the price for `/ah sell` |
| `/sellhelper ah_resell <0\|1>` | resell mode (`1` = `/ah resell`, `0` = GUI clicks 46 / 52) |

**Main flow:** item found (hand, hotbar, inventory) → stack split to the amount → `/ah sell <price>` repeated until the server answers that storage is full → `/ah resell` every 63 seconds → continue when the server reports a purchase → notify and switch off when the items run out.

**Anti-AFK flow:** server sends `Данная команда недоступна в режиме AFK` → any open screen is closed → forward movement until ~2 blocks displacement → backward movement until near the starting position → pending action (`/ah sell` or `/ah resell`) is retried automatically.

`ah_resell 1` (default) sends `/ah resell` directly. `ah_resell 0` opens `/ah`, clicks slot 46 (resell) and confirms in slot 52.

Config example (`config/sellhelper.json`, created automatically):

```json
{
  "itemId": "minecraft:shulker_box",
  "amount": 16,
  "price": 100000,
  "ahResell": 1
}
