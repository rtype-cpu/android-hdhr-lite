# android-hdhr-lite

A small, fast live TV app for Android TV and Google TV that plays the channels of an
[HDHomeRun](https://www.silicondust.com/) network tuner.

> **Not affiliated with Silicondust.** This is an independent hobby project. It is not made, endorsed or
> supported by Silicondust, and it is not their HDHomeRun app. "HDHomeRun" names the tuner it works with.

## Why does this exist

It began on another kind of TV. Hisense VIDAA TVs have no HDHomeRun app at all, so
[vidaa-hdhr](https://github.com/rtype-cpu/vidaa-hdhr) was written to fill that gap: there was no other
way to watch the tuner on that TV.

After using it for a while it turned out to be more than a stopgap. It was much more responsive than
Silicondust's own HDHomeRun app, and easier to use: press a button, pick a channel, watch it. That speed
and simplicity made me want the same thing on my Android TVs for everyday viewing, where the official
app is available but slower and heavier. This is that app.

Silicondust's app does a great deal more (recording, several screens). This one does one thing. The
channel list opens at once, a press moves at once, and the whole app is a few megabytes. It needs nothing
but the TV and the tuner.

## What it looks like

| | |
|---|---|
| ![The channel list](docs/channel-list.png) | ![A channel's guide](docs/guide.png) |
| The channel list, with what is on now | What is on later on one channel |
| ![Signal and what is on](docs/signal.png) | ![Settings](docs/settings.png) |
| Hold OK while watching: the signal, and now and next | Settings |

<sub>The whale is a stand-in for the broadcast, not a real programme. Photo: NOAA, public domain, via
[Wikimedia Commons](https://commons.wikimedia.org/wiki/File:HIHWNMS_Breaching_humpback_Whale_(48783306271).jpg).</sub>

## Highlights

- **Made for the simplest remote.** Everything works with the direction pad, OK and Back. Channel and
  number buttons work too, where a remote has them.
- **Quick menus.** The channel list, guide and settings are drawn by the app itself; a button press is on
  screen in a few hundredths of a second.
- **Channel list with logos and what is on now**, and one hold of OK to show All, HD, SD or Radio.
- **A programme guide for each channel**, about half a day ahead.
- **Still has a guide without the internet.** If Silicondust's guide service cannot be reached, or is
  switched off in settings, what is on is read from the broadcast itself.
- **Subtitles.** Teletext subtitles, which is how many DVB broadcasters send them and which Android's own
  player does not read, are read by the app and shown in the broadcaster's colours.
- **A one-word signal report**: Good, Interference detected or Bad. It counts what is actually lost on the
  way from the tuner, not only the tuner's signal figures, which can read 100% while the picture breaks up.
- **The TV's own hardware does the picture**: its decoders for H.264 and MPEG-2, and its own handling of
  SD and interlaced video. The screen is switched to match the broadcast: 50 a second for 25 or 50
  pictures a second, 60 for 30 or 60.
- **Finds the tuner by itself** on the home network. With more than one HDHomeRun in the home, settings
  chooses between them.
- **Radio channels** are in the list too.

## Installing

Download `android-hdhr-lite.apk` from the
[latest release](https://github.com/rtype-cpu/android-hdhr-lite/releases/latest) and install it on the
TV. It is not in the Play Store, so the TV has to be told to accept it. Either:

- **With a USB stick or a file app.** Put the file on a USB stick (or fetch it with a downloader app on
  the TV), open it with a file manager app on the TV, and allow that app to "install unknown apps" when
  the TV asks.
- **From a computer.** Switch on "USB debugging" (or "Network debugging") in the TV's developer
  options, then:

  ```
  adb connect <address of the TV>
  adb install android-hdhr-lite.apk
  ```

The app then appears among the TV's apps as **Live TV**. Later versions install over it and keep its
settings.

## Using it

| Button | While watching | In the channel list |
|---|---|---|
| OK | Opens the channel list | Watches the channel |
| Up / Down | Opens the channel list | Moves up and down |
| Hold OK | Shows the signal, and what is on now and next | Shows the next of All, HD, SD, Radio |
| Left | Back to the channel you were on before | Closes the list |
| Right | Opens settings | Shows what is on later on that channel |
| Back | Leaves the app | Closes the list |
| Channel up / down | Next or previous channel | Moves a page |
| Number buttons | Goes to that channel number | Goes to that channel number |

In the channel list a green dot marks the channel being watched, and each row shows the programme on now.

**Settings** (Right while watching; Left or Back closes it):

| Row | What it sets |
|---|---|
| Picture shape, this channel | Full screen, or 4:3 with bars, for SD channels; remembered for each channel |
| Sound track, this channel | Which sound track is played where a channel has more than one (audio description, for example); remembered for each channel |
| Subtitles | On or off |
| Programme guide and logos | From Silicondust's service, or the guide from the broadcast with no logos |
| HDHomeRun | The tuner in use. With more than one in the home, OK moves to the next; the choice is remembered |
| Help | The button list |

Volume and mute are the TV's own.

## What it needs

- An Android TV or Google TV device with Android 8 or later.
- An HDHomeRun tuner on the same home network, with its channel scan done.
- Nothing else. The app is not rooted, runs no service in the background, and gives the tuner back when
  it is left.

## What it asks of the network

- **The HDHomeRun**, on the home network: one question to find it (the tuner's own discovery, UDP port
  65001), then its channel list, its tuner status and the channel streams, all over ordinary HTTP.
- **Silicondust's services**, on the internet, for two things only: the programme guide and channel
  logos (`api.hdhomerun.com`, with the key the tuner itself supplies for this), and, only if the tuner
  did not answer on the home network, Silicondust's device discovery (`ipv4-api.hdhomerun.com`).
  Switching "Programme guide and logos" off in settings stops the first. Programme titles then come
  from the broadcast, and there are no logos.

To read the broadcast's guide the app receives each frequency whole for three seconds on a tuner nobody
is using, one frequency after another (about a minute for a city's worth, repeated after twenty minutes
when a list is opened), and for eighteen seconds when a channel's guide is opened. If every tuner is
busy it waits and tries later.

Nothing else is contacted, and nothing about you or what you watch is sent anywhere.

## How it works

- **The picture** is played by [Media3 ExoPlayer](https://developer.android.com/media/media3/exoplayer),
  which reads the tuner's stream and hands the pictures and sound to the TV's own decoders.
- **Everything over the picture** is one view that the app draws itself (`Ui.java`): no web page and no
  layout of standard widgets, which is what keeps it quick.
- **The stream is watched as it passes** (`Reception.java`): packets that are missing or marked damaged
  are counted for the signal report, and the teletext packets are handed to the subtitle reader
  (`Teletext.java`).
- **Subtitles are timed against the picture.** The stream is read a second or so before its pictures are
  shown; each subtitle is held back until the player reaches its moment.

| File | What it is |
|---|---|
| `app/src/main/java/au/home/hdhr/PlayerActivity.java` | The app: the player, the buttons, what is remembered |
| `.../Ui.java` | The channel list, guide, settings, help, banner and subtitles, and what each button does |
| `.../Data.java` | The channel list, the guide and logos, the tuner's signal figures |
| `.../Find.java` | Finding the tuner on the network |
| `.../Reception.java` | Counting what is lost from the stream |
| `.../Teletext.java` | Reading teletext subtitles |
| `.../Eit.java` | Reading the broadcast's own programme guide |
| `tools/` | Scripts for testing on a TV from a PC, and for drawing the app's tile |

## Building

Needs a Java 17 development kit and the Android SDK (platform 34, build tools 34). Put the SDK's
location in `local.properties` (`sdk.dir=...`), then:

```
python tools/make_release_key.py
./gradlew assembleRelease
```

The first line is run once: it makes your own signing key in `release-key/` (not part of the repository).
Keep a copy of that folder: Android only accepts an update to an installed app if it is signed with the
same key. The app is then at `app/build/outputs/apk/release/app-release.apk`. The first build downloads
the player library.

`./gradlew assembleDebug` builds a version signed with Android's throwaway debug key instead, which needs
no key of your own. An app signed with one key cannot be installed over one signed with another: remove
the old one first.

The tile's artwork is made by `python tools/make_banner.py` (needs Pillow).

### Testing tools

`tools/tv.py` drives a TV over the debugging link: it checks the TV is not in use, starts and stops
apps, presses buttons, and takes screenshots. `tools/measure.py` measures any TV app from the outside:
how steadily pictures reach the screen, channel-change time, processor and memory use. They take the
TV's address and the rest from the environment or from `tools/local.json`, which is yours and is not
part of the repository:

```json
{ "TV_HOST": "<address of the TV>", "HDHR_HOST": "<address of the HDHomeRun>", "ANDROID_SDK": "<SDK folder>" }
```

The app takes a few options when started over the debugging link, for testing:

| Option | What it does |
|---|---|
| `--es channel 7` | Starts on that channel |
| `--es box <address>` | Uses that HDHomeRun without looking for one |
| `--es boxes <address>,<address>` | Takes these as the HDHomeRuns found |
| `--ez tunnel true` | Asks the player for tunneled playback |
| `--ez demo true` | Demonstration mode: invented channels and programmes, no tuner and no player |
| `--es backdrop <address of a picture>` | Draws that picture in place of the broadcast, under the menus. The pictures above were made this way |

For example: `adb shell am start -n au.home.hdhr/.PlayerActivity --ez demo true`

## Not there yet

- Choosing between several HDHomeRuns has only been tried with one real HDHomeRun and a pretend second.
- Broadcasts at 30 or 60 pictures a second: the app now asks the screen for 60 for them, but this has
  only been tried on 25 and 50.
- The broadcast's guide has only been tried on Australian DVB-T. ATSC (North America) sends its guide
  differently and is not read.

## Reports and fixes

Both are welcome. If you have worked out a fix, send it as a pull request. If you have found a problem
and have no code for it, open a bug report: say which TV or box, which Android version, which HDHomeRun,
and what you saw.

## How this was made: AI use

In the interest of transparency: **most of this project was written by an AI assistant.** The app and
these pages were written by Anthropic's Claude (through Claude Code), working with the TV's owner. The
owner set the goals, made the decisions, and did the testing that needs a person: watching the screen,
listening, and using the remote. The assistant wrote and ran the code and the measurements.

What that means for you:

- The code has been tested by use on one TV. It has **not** had an independent review by an experienced
  developer.
- Statements in these pages about what was tested and what was not are meant literally.

## Credits and thanks

- **[Media3 / ExoPlayer](https://github.com/androidx/media)** by Google and its contributors: the player.
- **Silicondust**: for the HDHomeRun, its documented HTTP interface, and the guide service and channel
  logos they provide to HDHomeRun owners.
- **[vidaa-hdhr](https://github.com/rtype-cpu/vidaa-hdhr)**: the sister project, where the interface,
  the reception count and the teletext reader were first worked out.

See [THIRD-PARTY.md](THIRD-PARTY.md) for licences.

## Licence

MIT: see [LICENSE](LICENSE).

HDHomeRun and Silicondust are their owner's names and product names, used here only to say what the app
works with. Android, Android TV and Google TV are Google's.
