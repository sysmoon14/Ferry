# Ferry

An Android TV IPTV player built to be driven by Home Assistant: MQTT discovery, deep links, and a phone-friendly web config page so you never type a URL with a D-pad.

> Working name. Package is `dev.sysmoon.ferry`; rename with Android Studio's *Refactor → Rename package* plus `applicationId` in `app/build.gradle.kts`.

## Features

| Area | What you get |
|---|---|
| Sources | M3U / M3U Plus, Xtream Codes, and BBC iPlayer (UK). Favourites, hidden channels and order survive refreshes, even when the provider renames a channel |
| Duplicates | Backup / other-quality copies of a channel fold into one row; the best stream plays first. If a stream fails, drops or stalls (when tuning in or mid-programme), Ferry switches to the channel's other streams in turn, then keeps retrying for a minute. Streams that failed in the last two days move down the list. Long-press OK to pick a stream: your pick plays first from then on, until you choose **Let Ferry choose**. In the Sky layout, ITV 1, BBC One, BBC Two, STV and UTV also fall back to the playlist's national and other-region copies |
| Sky layout | Optional: channels numbered and grouped like a Sky box (Entertainment, Movies, Sports…), for your Sky region, using Sky's own channel list |
| Menu | Main menu: Search, Favourites, Sports, TV Guide, Channel List, Settings. TV Guide and Channel List have their own group list |
| Guide | EPG grid (TV Guide) or channel list (Channel List). The menus hide while you browse; Back brings them back. Up/down keeps your place in time |
| Guide gaps | Channels the provider has no guide for are filled from Sky's schedules, then from any backup XMLTV feeds you add |
| Catch-up | Xtream archive: play past programmes from the guide or the player card, with seeking |
| Player | Info card that rises from the bottom of the picture, icon controls (restart, ±30s, pause, live, last channel, sleep, options), number entry, channel up/down. Options: audio track, subtitles, picture zoom, streams, hide channel. Long-press Info for playback stats. HDR streams play as HDR (the TV switches mode; the card shows **HDR**), and falling back to an SDR backup switches back cleanly. Resuming the last channel at launch goes straight into the stream |
| Mini player | Back from a stream keeps it playing in a corner tile over the guide; picking the same channel goes back to full screen without the info card |
| Reminders | OK on a programme that hasn't started sets a reminder, for that showing or for every episode; a pop-up two minutes before offers to switch. Settings lists them all |
| Search | Channels, then programmes: on now, coming up, and catch-up. From the main menu |
| Provider lists | Every category and stream exactly as your provider lists them (backup streams, hidden channels and channels the Sky layout leaves out included), at the bottom of the group list, in Search and on the web page. Plays the one stream you pick, with no fallback |
| Previous channel | Flip between the last two channels (remote's last-channel key, or the controls row) |
| Recently watched | A group in TV Guide / Channel List with the channels you've watched lately |
| Sleep timer | 15–120 minutes from the controls row or Home Assistant, with a one-minute warning |
| Keep in sync | A box can follow another Ferry and pick up its setup changes automatically |
| Football | Fixtures for the competitions you pick; finds every stream in your playlist that might show a match (Sky's guide, your guides, channel names), scores that keep up while you look, learns which channels work, says when one of your teams scores (if you turn that on), reminds you before kick-off (one match or every one of My teams'), tells HA about the next match |
| Start-up | Optionally opens straight into the last watched channel; the guide reopens on the section and group you left. "Still watching?" after hours with the remote untouched |
| Web config | Phone-friendly page with PIN/QR pairing at `http://<tv-ip>:8765`, including backup & sync between boxes |
| Home Assistant | MQTT discovery, deep links, REST API, mDNS (`_ferry._tcp`) |

## Build

Open the folder in Android Studio (Ladybug or newer), let Gradle sync, run on your TV. Versions live in `gradle/libs.versions.toml`, so bump them there if Studio offers newer ones.

```
./gradlew installRelease      # faster on TV boxes; installDebug for diagnostics
./gradlew test                # parser, duplicate-merging and Sky matching tests
```

## Releases & updates

- **Release:** either tag a version and push it (`git tag v0.3.0 && git push origin v0.3.0`), or on GitHub
  go to **Actions → Build → Run workflow** and enter the version. CI builds it and publishes a GitHub release with `ferry.apk` (and `ferry-debug.apk`), with notes generated from the commits.
- **Updating the boxes:** each Ferry checks the latest release when it opens and every 30 minutes in the
  background (for Home Assistant). If it's newer, Ferry offers **Update now / Later** — never over
  full-screen viewing — then downloads it and opens Android's install prompt (press **Install**). Settings,
  sources and favourites are kept, and Ferry restarts on the new version.
  - The first time, Android may ask you to allow Ferry to *install unknown apps*.
  - **Settings** shows the installed version with **Check for updates** / **Update to x.y.z**.
  - In Home Assistant each box has an **update** entity (`update.<name>_ferry`): it shows when a release is
    waiting, and **Install** starts the update on that TV (confirm on the TV). To pop the confirmation up
    while Ferry isn't open, Ferry needs *Display over other apps* (see below); without it the update waits
    and asks the next time Ferry is opened.
- **Every push to main** still publishes the rolling `nightly` pre-release. A nightly reports itself as
  `<latest tag>+dev.<run>` and is only offered newer tagged releases.
- **Branding:** `branding/` has the icon and banner sources. For Projectivy Launcher use the transparent
  `ferry-projectivy-clear-1280x720.png` (light text, for dark tiles) or `…-clear-dark-…` (dark text, for light
  tiles); square transparent icons are `ferry-icon-clear-512.png` / `ferry-icon-clear-dark-512.png`.

## First run

1. Launch Ferry. With no playlists yet it opens on **Settings**, which shows the pairing code.
2. Scan the QR code with your phone. It opens the config page and pairs automatically (the QR carries the PIN).
3. **Sources → Add**: paste an M3U URL (+ optional EPG URL) or Xtream server/username/password.
4. **Channels → Groups**: tick the provider groups to **Use**. With the Sky layout on, tick **Own section** for any group
   you want as its own entry in the guide alongside Sky's sections.
5. **Home Assistant**: enter your MQTT broker (tick **Use TLS** if it needs it), *Test connection*, *Save*.

Setting up a second box? Use **Device → Backup & sync** instead (below).

## Using it

### Menus

Ferry opens on the **main menu**, a rail down the left: Search, Favourites, Sports, TV Guide, Channels,
Settings. It shows icons while you browse and opens out with labels (dimming what's behind) when it has focus.

- **Favourites** goes straight to a guide of your favourite channels.
- **TV Guide** (programme grid) and **Channels** (one row per channel, with what's on now and next) open
  their **group list** first (Recently watched, All channels / Sky sections, your playlist's groups); pick
  a group to browse it.
- **Sports** is the football finder (below).
- The group list slides away while you browse so the guide gets the whole screen. **Back** walks back up:
  channels → group list → main menu. **Back** in the main menu exits Ferry and stops anything playing.

### Look

One quiet navy palette with a single gold accent: gold means *focused*, *selected* or *the thing to press*.
Red is only ever **live**, blue is catch-up and notices. Type is Inter (bundled), with tabular figures so
clocks and channel numbers line up. Focus is a gold ring on a lifted row — no bouncing. The player's info card
rises from the bottom of the picture with round icon controls; Settings is a short list with a pairing card.
Everything is in `ui/Theme.kt` (colours, type, shapes, focus, tags, dialogs, icons).

### Guide

- The grid is compact and fills the screen (about ten and a half channels on a 1080p TV).
- Up/down in the grid keeps you lined up with the time you were on, whatever the programme lengths.
  **CH+/CH−** page a screenful of channels; **Play/Pause** jumps the grid back to now.
- **Fast-forward / rewind** jump to the next or previous morning, midday or evening, as far as the listings
  go (up to a week). Holding OK on a channel has **Go to an evening** too, for remotes without those keys.
- **Number keys** go to that channel in the list.
- Programmes too short to have their titles read are drawn as one block with the neighbours; the one
  highlighted opens out over them.
- Programmes are loaded for the rows on screen (plus a margin) as you scroll, so long lists stay quick.
- **OK** on a live programme plays it; on a past programme with catch-up it plays from the start; on one that
  hasn't started it sets (or clears) a reminder, shown with a bell.
- **Long-press OK** on a channel: favourite it, hide it, or pick which of its streams to play.
- **🔍 Search** (main menu) finds programmes and channels as you type: channels first, then what's on now,
  what's coming up, and the last week of catch-up, newest first. OK plays, plays catch-up, or sets a
  reminder, depending on when the programme is on; Back from something you played returns to the results.
- **🕘 Recently watched** (top of the group list) lists the channels you've watched lately, newest first.
- **Provider lists** (bottom of the group list) is the fallback for when Ferry's own lists leave out a stream
  you want. It shows your provider's categories in the provider's order and, inside one, every stream on its
  own row: backup streams Ferry folded into another channel, hidden channels and channels the Sky layout
  doesn't use included, under the provider's own names. **OK** plays exactly that stream: if it fails, Ferry
  doesn't switch to another one. Back goes to the categories, then the group list. Search's **Provider
  lists** button adds every matching stream to the results, and the web page's **Channels** tab has the same
  lists with a **Play** button per stream.

### Player

- **OK** shows the info card: now, previous and next programme, progress.
  - **Up/down** browses other channels on the card (no video preview: providers usually allow one stream);
    **OK** switches to the one shown.
  - **Left/right** steps through earlier and later programmes; **OK** on an earlier one plays it from catch-up.
  - **OK** on the channel you're watching opens the controls: Restart (from the programme start, via
    catch-up), back/forward 30 s, pause, Live, Last channel, Sleep (cycles 15 / 30 / 60 / 90 / 120 min /
    off) and Options.
  - **Options** (also the Menu key, or long-press OK): favourite, **Audio** track (where the stream has
    more than one), **Subtitles** (off / the stream's tracks), **Picture** (Fit / Stretch / Zoom, remembered),
    **Hide channel**, and the channel's streams.
- **Long-press Info** shows playback stats: resolution, frame rate, codecs, bitrate, buffer, dropped frames,
  decoder and whether tunnelling is on. Press Info (short) for the card as usual.
  - **OK** on a programme that hasn't started sets a reminder.
- **Last-channel key** (where the remote has one) flips to the previous channel.
- **Number keys** tune by channel number (Sky numbers when the Sky layout is on), and say so if there isn't one.
- **CH+/CH−** count every press and tune where you stop, so three quick presses are three channels on.
- **Pausing** live TV for more than a moment carries on from where you were, on channels with catch-up;
  elsewhere it goes back to live and says so. A catch-up programme that ends goes on to the next one.
- **Back/forward 30 s** in catch-up add up: press five times and it goes two and a half minutes. Most
  providers can only start a recording on a whole minute, so there a skip lands on the next one.
- **Play, pause and stop** work from other apps' controls too (Home Assistant, a phone remote, voice).
- **Back** returns to the guide with the stream still playing in the **mini player** (top-right). Pick the
  same channel to go back to full screen (the info card only pops up when the channel changes). Back from
  the main menu exits Ferry, and leaving Ferry (Back or Home) stops playback.

### Sky layout

Turn it on under **Groups → Sky layout** and pick your region (it sets the regional BBC / ITV channels).
Ferry downloads Sky's channel list (satellite and Sky Q streaming lineups) once a day and matches your
playlist to it by name and guide ID, including Sky's seasonal renames (Sky Sports NFL ↔ Action, BT Sport →
TNT Sports). Anything it can't match by name is compared by schedule (same programmes at the same
times). Channels still unmatched are listed in the web page with a **Pick…** search so you can match them
by hand; manual picks stick across refreshes.

### Football

**⚽ Sports** (main menu) shows fixtures from ESPN's public data for the competitions you pick in
Settings or on the web page (Premier League and Champions League by default). There are 37 to choose
from, listed by where they are: England down to the National League, the cups and the Women's Super
League; Scotland; the European cups; the big leagues and cups abroad; and internationals,
with qualifiers and friendlies. Each one you add is one more thing to fetch, so pick the ones you
follow. Tabs: **★ My teams** (pick clubs under **Clubs**), **Today** (live and
today's games), one per competition. The last scores show at once and each competition then catches up
on its own; while the screen is showing, live scores refresh every minute. Postponed and abandoned
matches say so. Choosing a match shows **Watch** (the best stream, one press),
**Remind me** (a pop-up five minutes before kick-off that opens this list; for a My teams match, also
**Every My teams match**), then every stream that
might show it, grouped as *Your UK channels* / *Other countries* / *Club & event channels*, best
first, with the reason, quality and country. The quick checks show at once and the list grows as the
slower ones finish:

1. **Channel name** with both teams (providers rename event channels on match day, e.g.
   "EPL02: Bournemouth 15:00 Leeds 31/10"); dated channels for another day are ignored.
2. **Sky's own guide** (with the Sky layout on) for the Sky Sports / TNT Sports / Premier Sports
   channels it matched: Sky lists "Live UEFA Champions League: Fenerbahce v Liverpool" a week out,
   long before most providers' guides reach the day.
3. **Guide data** around kick-off naming both teams, in any language/spelling, on any channel
   (hidden groups included, so foreign sports channels count).
4. One team plus the competition in the guide, the club's own channel, or a broadcaster ESPN lists
   (including its numbered event channels, e.g. "Peacock | Event 1").
5. **Channels dedicated to the competition** ("SuperSport Premier League", "Optus Sport 1", "Hub Premier 1",
   "True Premier Football 1") when it's the only game on at that time — even with no guide. Only the first
   two of a numbered family count; replay/24-7 loops don't; multi-view feeds are labelled as such.
6. Just the competition at kick-off on a sports channel (weakest).

"Around kick-off" means a listing starting up to 75 minutes before (build-up shows that run into the
game, e.g. Viaplay's 15:30 "Premier League" for a 16:30 kick-off) and lasting no more than 4 hours.

Other sports (incl. darts' "Premier League", and basketball clubs that share a football club's name),
other countries' "Premier Leagues", youth/women's games, old matches shown again,
magazine shows ("Preview", "Highlights", "Jej Wysokość Premier League"), other clubs' own channels
(MUTV, LFC TV) and look-alike names are filtered out; UK streams rank first. **Ferry learns which
channels show a competition**: a stream played from this list that is still playing ten minutes later
(so it was the right match, not one you tried and left) is remembered and boosted next time. Playing a
stream makes the list the channel up/down list — ▲ ▼ move through the candidates, nothing switches
on its own; Back returns to the list.

**Goal alerts** (off by default; Settings, or the web page under your clubs) put a small note in the corner
when there's a goal in a My teams match and you're watching something else in Ferry: the score, who
scored and when, for ten seconds, taking no button press. A goal that's then ruled out is said too. It
never spoils a match: it stays quiet about one that is on, or was in the last five minutes, and when it
can't tell ("Live Premier League", or anything on a sports channel that isn't plainly another match or
another sport) it takes it that the match is on. It's quiet on the Sports screen too, and when Ferry isn't on screen. Scores are asked for once a minute, only while one of your clubs is playing.

Home Assistant gets `sensor.<name>_next_match` (kick-off of the next My teams match, with title,
competition, score and a `deep_link` attribute such as `ferry://football/401915382`), so an automation
can turn the TV on and open the finder at kick-off. `ferry://football` opens the Sports screen.

For diagnosing results: `GET /api/football/fixtures` lists upcoming fixtures with their ids, and
`GET /api/football/candidates?event=<id>` returns the finder's results with reasons (it works in the
background: a 202 means ask again in a few seconds). `GET /api/guide/search?q=liverpool&from=&to=` shows
which guides mention something in a time window.

### Reminders

Set from the guide, the info card or search. Two minutes before the programme starts (or when Ferry is
opened while it's on) a pop-up counts down and offers **Watch now**. Two that are due together are shown
one after the other.

**Every episode** reminds you of each later showing of the same title on that channel, adding new ones
as they reach the guide (up to 20 ahead). **Every My teams match** does the same for your clubs. Match
reminders follow a kick-off that moves, and go if the match is postponed. **Settings › Reminders** lists
everything that's set; OK on one cancels it, and cancelling a single episode leaves the rest.

Home Assistant gets an `event.<name>_events` event (`reminder`) and a
`sensor.<name>_next_reminder`, so an automation can, for example, turn the TV on or send a notification.

### Sleep timer

From the controls row (**☾ Sleep**) or Home Assistant's `number.<name>_sleep_timer`. In the last minute
Ferry shows a warning; any button keeps watching. When it runs out playback stops, Ferry returns to the
guide, and HA gets a `sleep` event (handy for turning the TV off).

### Still watching?

After a stream has played for hours with the remote untouched (4 by default; set it in Settings or on
the web page's Device card, 0 = never) Ferry asks **Still watching?** and waits a minute for any button. If nobody answers,
playback stops and the guide shows, so a TV left on overnight isn't streaming to nobody. Turning the TV off
and on again counts as a button press, and the clock doesn't run while the screen is off.

### Refreshes

Playlists and guides reload every 12 hours per source, but not while something is playing: the refresh
waits for playback to stop (at most two hours). So does everything else that is heavy work for a TV:
matching the Sky layout, filling guide gaps, and downloads that Keep in sync or a changed option asks for.
Whatever piles up meanwhile is done in one go. **Refresh now**, adding a playlist and importing a file run
straight away, and the web page shows what is running, what is waiting and what went wrong. New listings
replace old ones in place and whatever a source no longer lists is dropped afterwards, so the guide
never goes blank mid-refresh.

- **A guide that can't be read** (or comes back empty) leaves the old listings alone. The channels still
  refresh, and only the guide is tried again: after half an hour, then less and less often.
- **A playlist that suddenly has under half its channels** is taken for a bad day at the provider: Ferry
  keeps the old list and says so. If the next refresh finds the same, that is the new list.
- **Favourites, hidden channels and order** are kept separately from the playlist, so a channel that
  disappears for a while comes back as you had it.

### Guide gaps

After each refresh Ferry looks for channels with nothing in the guide for the next few hours and fills them,
first from Sky's own schedules (for Sky-matched channels), then from any **backup guide data** XMLTV URLs
added under **Guide**.

**Sports guides from other countries** (on by default, under **Guide**) then fills foreign sports channels
— hidden ones too — from the free [epgshare01](https://epgshare01.online/epgshare01/) guides, so the football
finder can see what they're showing. beIN's own guide comes first (it also covers the Arabic "AR:" beIN
channels), then up to 14 countries, football-rights markets first (UK, IE, ES, PT, FR, IT, DE, NL, Nordics,
ZA, AU, US…). A channel's country comes from its name or group ("NO: V Sport 1", "SuperSport | ZA",
"Netherlands Locals") or its guide ID. Ferry reads epgshare01's file list each day, so renamed files
(e.g. the US guide) are still found.

### Backup & sync between boxes

**Device → Backup & sync → Export settings** downloads a JSON file with this box's playlists, options, Sky
layout and picks, group choices, favourites, channel order, hand-picked streams, My teams and competitions.
On the other box's web page, **Import settings…** makes it match: playlists already there (same server and
login) are kept, others are added, and ones not in the file are removed. Only new or changed playlists are
downloaded; favourites and the like are applied where they are. Each box keeps its own name, pairing and
Home Assistant identity, and downloads its own guide.

The file has no login in it anywhere unless you tick **Include logins**: no passwords or usernames, no
stream addresses (they contain the login), and no playlist or guide link that may be a private one, which is
any link that isn't plainly to a public file. The page lists what was left out. Playlists the other box
already has keep their logins and links; new ones say there that they need theirs, and favourites are put in
place once it is entered. With logins, keep the file private.

**Keep in sync** (same card) makes a box follow another Ferry: pick it from **Find Ferry boxes** (or enter
its address) and type the PIN shown on its **Settings** screen. Ferry says how many playlists each box has
and asks before it replaces anything. It then takes over the setup, checks every 15 minutes and applies any
changes. It's one-way: make changes on the box you follow.

**Undo last import** puts back the setup this box had before the last import, or before it began to follow
another box (which it then stops doing). A setup with no playlists is never applied to a box that has some.

### Let HA bring Ferry to the front

On Android 10+ an app can't start its own activity from the background unless it has *Display over other apps*. Grant it once:

```
adb shell appops set dev.sysmoon.ferry SYSTEM_ALERT_WINDOW allow
```

Without it, MQTT/API commands still work while Ferry is open; from the background, use the Android TV Remote deep link below instead.
The web page says so when Play can't work for this reason, and `/api/play` answers 409.

## BBC iPlayer (optional, UK only)

Add a source of type **BBC iPlayer** in the web UI and pick your BBC One region. Ferry adds BBC One
(your region), Two, Three, Four, News, Parliament, CBBC, CBeebies, Scotland, Alba and S4C as their
own **BBC iPlayer** group, separate from your playlists, with schedules from iPlayer.

- Stream addresses are fetched from the BBC each time a channel is played (HD first, SD fallback).
- UK only; a TV Licence is required to watch live TV.
- Unofficial: it uses the same public request as Streamlink (see `NOTICE.md`) and may break if the
  BBC changes things. No DRM is involved and Ferry doesn't bypass any.
- The ✓ button next to the source in the web UI checks every channel from the TV's own connection.

## Home Assistant

### MQTT entities (one device per TV)

Each TV's device page has a **Visit** link to its web setup page.

| Entity | What it does |
|---|---|
| `select.<name>_favourite_channel` | Favourites; choosing one tunes the TV |
| `select.<name>_stream` | The playing channel's streams, in the order Ferry tries them. Choosing one plays it and keeps it as that channel's first choice; **Automatic** lets Ferry choose again |
| `sensor.<name>_state` | idle / buffering / playing / paused / error. Its attributes carry the details: channel, logo, tvg_id, programme times and description, the stream playing, `hdr`, the deep link |
| `sensor.<name>_channel`, `_programme`, `_next_programme` | The names only (the details are attributes of `_state`, so Home Assistant's recorder stores them once) |
| `sensor.<name>_resolution`, `_bitrate`, `_dropped_frames`, `_buffer` | Picture quality (diagnostic). `_resolution` also has `frame_rate`, `video_codec`, `audio_codec` and `tunnelled` as attributes |
| `sensor.<name>_programme_progress` | Programme progress % |
| `button.<name>_channel_up` / `_channel_down` / `_stop` / `_pause_play` / `_previous_channel` / `_back_to_live` | Remote keys |
| `image.<name>_channel_logo` | Logo of the channel playing; Ferry's icon when nothing is |
| `number.<name>_sleep_timer` | Minutes left; set it to start the timer (0 = off) |
| `sensor.<name>_next_reminder` | Next reminder, with the full list as attributes |
| `sensor.<name>_next_match` | Kick-off of the next match for My teams (timestamp), with title, competition, score and `deep_link` attributes |
| `event.<name>_events` | `reminder` (a reminded programme is starting), `sleep` (timer stopped playback), `failover` (fell back to another stream: `channel`, `reason`, `from_stream`, `to_stream`) and `backstop` (retuned a frozen stream) |
| `update.<name>_ferry` | Installed vs latest GitHub release; **Install** downloads it and asks to confirm the next time Ferry is on screen (never over another app) |
| `sensor.<name>_last_crash` | When Ferry last crashed, froze, was closed by the TV to free memory or caught an error (diagnostic), with the error, where in the code, the version, whether it closed Ferry and whether it reopened the channel, and the last 25 lines of Ferry's log |

Topics (`base = ferry/<device-id>`):

```
base/availability   online | offline (LWT)
base/state          JSON status, retained
base/cmd/play       tvg:BBCOne.uk | id:<channelId> | number:101 | 101 | <channel name>
base/cmd/channel    favourite name (used by the select)
base/cmd/stream     a stream's label from the stream select, or Automatic
base/cmd/key        up | down | stop | pause | previous_channel | live
base/cmd/sleep      minutes (0 = off)
base/stats          picture quality (JSON, retained): resolution, bitrate_kbps, dropped_frames, buffer_seconds…
base/logo           logo URL of the channel playing (Ferry's icon when idle)
base/reminders      next reminder + list (JSON)
base/event          {"event_type": "reminder" | "sleep" | "failover" | "backstop", ...} (not retained)
```

```yaml
action: mqtt.publish
data:
  topic: ferry/<device-id>/cmd/play
  payload: "tvg:BBCOne.uk"
```

### Deep links (Android TV Remote integration, ADB, NFC)

```
ferry://tvg/<tvg-id>     best choice: survives playlist re-imports
ferry://number/<n>
ferry://name/<url-encoded name>
ferry://channel/<channel-id>   add ?tvg=<tvg-id> to still find it after the playlist renames it
ferry://stream/<channel-id>    that stream only, as the provider lists play it (no fallback)
ferry://last
ferry://guide                  the TV guide, near the channel last watched
ferry://football               the Sports screen
ferry://football/<event-id>    one match's streams (id from the next match sensor or /api/football/fixtures)
```

```yaml
action: media_player.play_media
target:
  entity_id: media_player.living_room_tv   # Android TV Remote entity
data:
  media_content_type: url
  media_content_id: ferry://tvg/BBCOne.uk
```

ADB / Tasker:

```
adb shell am start -a android.intent.action.VIEW -d "ferry://tvg/BBCOne.uk"
adb shell am start -a dev.sysmoon.ferry.action.PLAY --es tvg_id BBCOne.uk
```

NFC tags can hold the `ferry://` URI directly.

### REST (for `rest_command`)

Pair once to get a token (`POST /api/pair {"pin":"123456","label":"Home Assistant"}`), then use it as below.
The web page's **Device → Paired devices** lists everything paired and can unpair one at a time; a token that
isn't used for 90 days stops working.

```yaml
rest_command:
  ferry_play:
    url: http://<tv-ip>:8765/api/play
    method: post
    headers: { Authorization: !secret ferry_token }   # "Bearer <token>"
    content_type: application/json
    payload: '{"tvgId": "{{ tvg_id }}"}'
```

## API

All under `/api`, `Authorization: Bearer <token>` (WebSocket: `?token=`).

| Method | Path | |
|---|---|---|
| POST | `/pair` | `{pin}` → `{token}` (no auth; 5 wrong PINs = 60s lockout) |
| GET | `/status` | now playing, with `playback` stats (resolution, fps, bitrate, codecs, decoder, dropped frames, buffer). `canOpen` is false when Play can't bring Ferry to the front |
| WS | `/ws` | status pushes |
| GET/POST | `/sources` | list / add (triggers import). `refreshing`: being downloaded; `waiting`: once nothing is playing; `needsLogin`: its login was left out of the backup it came from |
| PUT/DELETE | `/sources/{id}` | edit (`password: null` keeps it) / delete |
| POST | `/sources/{id}/refresh` | |
| GET | `/channels?q=&group=&limit=&offset=` | paged |
| PATCH | `/channels/{id}` | `{favourite?, hidden?}` |
| GET | `/groups`, `/favourites` | |
| GET | `/favourites/now` | what each favourite is showing: `id`, `title`, `start`, `stop` (epoch ms), and `next`, `nextStop`; channels without a guide are left out |
| GET | `/popular/now` | what most people are likely to be watching: a `channel` and its `now` (as above) for each big match being played (with `match` and `competition`), then the UK's most watched channels in order. It goes by which channels the country watches most, not by live viewing figures |
| GET | `/programmes?q=` | programmes with that in their title, on now first and then the soonest (up to 12, visible channels only): `channel`, `title`, `start`, `stop` (epoch ms), `reminder` |
| GET | `/channels/{id}/later` | what is on that channel now and what follows (up to 12): `title`, `start`, `stop` (epoch ms), `reminder` |
| GET | `/channels/{id}/stream?skip=&max=` | one stream for an app on the TV to play itself, best first: `id`, `url`, `agent` (the User-Agent to use). `skip` leaves out one already tried, `max=1080` any named as sharper. With none, `why`: `playing` (Ferry has a stream open), `full` (the TV account has none to spare) or `none`. **Only answers apps on the same TV**, as the address has your TV account's login in it |
| POST | `/channels/{id}/stream/failed` | `{stream}`: that one wouldn't play, so it moves down the channel's list for a while. Same TV only |
| GET | `/reminders` | the reminders that are set: `channelId`, `channel`, `title`, `start`, `stop`, `fixtureId` (for a match) |
| POST | `/reminders` | `{channelId, start, on?}` sets the reminder for the programme starting then, or removes it (`on: false`) |
| POST | `/reminders/cancel` | `{channelId, start, fixtureId?}` cancels a reminder as `/reminders` lists it |
| POST | `/reminders/take` | the reminders that have come due and nobody has been shown yet; Ferry then leaves showing them to the caller |
| POST | `/groups/hidden` | `{group, hidden}` |
| POST | `/favourites/order` | `{ids: [...]}` |
| POST | `/play` | `{channelId? tvgId? number? name?}`; 409 if Ferry isn't on screen and may not open itself |
| GET | `/provider/categories` | the provider lists' categories: `sourceId`, `source`, `name` (null = none), `count` |
| GET | `/provider/streams?source=&group=` | a category's streams in the provider's order (leave out `group` for the ones without a category): `id`, `name`, `tvgId`, `group`, `number`, `quality`, `backup`, `hidden` |
| GET | `/provider/search?q=&limit=` | every stream whose name matches, backups and hidden ones included |
| POST | `/provider/play` | `{id}` plays that stream only, with no fallback |
| POST | `/key` | `{key}`; `up`, `down` and `last` with nothing playing open Ferry on the last channel |
| GET/PUT | `/mqtt` | passwords are write-only; GET says whether it is `connected`, `since` when, and the `lastError` |
| POST | `/mqtt/test` | |
| PUT | `/device` | `{name}` |
| GET | `/tokens` | paired devices: `id`, `label`, `pairedAt`, `lastUsedAt`, `current` |
| DELETE | `/tokens/{id}` | unpair one device |
| POST | `/tokens/revoke` | unpair everything |
| GET/PUT | `/groups/detail`, `/groups/visible` | group list with hidden state / set the groups to use |
| GET/PUT | `/sky` | Sky layout status / `{enabled, region, extraGroups}` |
| PUT | `/sky/override` | `{number, channelId?}` manual Sky match (null clears) |
| GET/PUT | `/options` | `{mergeDuplicates?, resumeLastChannel?, backupEpgUrls?, sportsGuides?, idleStopHours?, competitions?, myTeams?, guideComfortable?}` (GET lists `allCompetitions`) |
| GET | `/football/teams` | the clubs in the chosen competitions, for `myTeams`: `id`, `name`, `logo` |
| GET/POST | `/update` | the installed and latest version and how an update is getting on / `{install?}`: install it, or look for one |
| POST | `/guide/fill` | fill guide gaps now |
| GET | `/export` | settings export; `leftOut` lists what may carry a login. Add `?secrets=1` to include it all |
| POST | `/import` | apply an export to this box |
| GET/POST | `/import/undo` | whether there is an import to undo / undo it |
| GET/PUT/DELETE | `/sync` | follow status / follow `{url, pin}` / stop following |
| POST/DELETE | `/sync/look` | `{url, pin}` pairs and says how many playlists each box has, changing nothing / not following it after all |
| GET | `/sync/peers` | other Ferry boxes found on the network |
| POST | `/sync/now` | check the followed box now |
| GET | `/debug/crash` | the last crash / caught error with its stack trace (plain text) |
| GET | `/debug/log?n=` | Ferry's own log: the last 600 lines (plain text), whatever the TV's logcat buffer has done. Linked from the web page's Device card |

## Layout

```
app/src/main/java/dev/sysmoon/ferry/
  FerryApp.kt          AppGraph (manual DI)
  FerryService.kt      foreground service: server, MQTT, NSD, refresh loop; BootReceiver
  MainActivity.kt      screens + intent handling
  DeepLinks.kt         ferry:// and PLAY intent parsing/building
  RemoteCommands.kt    shared command handling for MQTT + API
  GuideWork.kt         queue for refreshes, Sky matching and gap filling, which wait for playback to stop
  CrashGuard.kt        crash reports, and reopening after one
  data/                Room entities/DAOs, repository (import/refresh), DataStore settings
  parse/               M3U, XMLTV parsers (pure Kotlin, unit-tested)
  player/              PlayerController (single ExoPlayer, now/next state)
  server/              Ktor config server + DTOs
  mqtt/                HA discovery bridge (HiveMQ client)
  net/                 local IP, mDNS advertiser
  ui/                  Compose for TV screens
app/src/main/assets/web/index.html   config page (no build step)
```

## Notes / known gaps

- Up on the remote = previous channel in the list, Down = next.
- CI publishes `ferry.apk` (release: R8-minified, about half the size of debug, recommended) and
  `ferry-debug.apk` to the rolling `nightly` release.
- If a live stream that was playing fails, drops or freezes for 10 s, Ferry first restarts the same stream
  (same quality, same timing — like flicking away and back; up to 3 times a minute). If that doesn't stick
  it moves through the channel's other streams (each once), then retries from the best one; it only gives up after 3 full rounds.
  If a stream is turned down as if the account were in use, Ferry asks the provider for its count of connections. When
  they really are all taken, the other streams on that account are left alone: Ferry asks a few more times over about ten
  seconds, then says so, with the count. When there's room, it's only that stream, and Ferry moves on to the next.
  A stream that has played steadily for 30 s resets the round. HLS streams that fall behind the live
  window jump back to live instead of switching.
- **Buffering:** Ferry starts a stream after 1.5 s of video, then builds up to 50 s (or 48 MB) of
  buffer; after a rebuffer it waits for 5 s of video before resuming, so one Wi-Fi wobble doesn't
  turn into a run of stalls. Playback is *tunnelled* where the TV supports it (video goes straight to
  the display with A/V sync in hardware — what 4K HDR needs; the Shield does, the Philips' audio
  path doesn't: Ferry notices the first failure, turns tunnelling off for good on that box and
  carries on), and if the preferred decoder won't start Ferry falls back to the next one.
- The failover rules live in `player/Recovery.kt` (no player in it, so they're unit-tested):
  restart the same stream (max 3 a minute) → next untried stream → a round from the best one
  (max 3 rounds a minute) → give up.
- **Backstop:** if a live channel is meant to be on but nothing has moved for a minute — frozen picture,
  endless buffering, or stuck on an error — Ferry retunes from scratch: the same stream first, then the
  channel's next stream (at most 4 times in 10 minutes).
- **Crash protection:** an error in background work (guide refresh, timers, MQTT) is recorded and Ferry
  carries on. If Ferry does crash while a live channel is on, Android restarts it and Ferry reopens on
  that channel within a few seconds (at most twice in 10 minutes, so a crash loop can't keep it cycling).
  Either way it shows up in HA as **Last crash**, with the tail of Ferry's own log (`/api/debug/log` has
  all of it). Crashes inside the video decoder, freezes and being closed for memory leave Ferry no chance to
  note anything, so they are read back from Android at the next start (Android 11 and later). Ferry's
  player only ever runs on the main thread. In tunnelled mode the backstop judges "frozen" by the playback
  position alone, since the decoder's frame counters don't tick there.
- Leaving the app (Home) stops playback; the service keeps running for HA control.
- Most providers allow one stream per account at a time; a second box (or another app) on the same
  account gets "provider refused the stream (HTTP 407)".
- The web server, MQTT and the update check start about three seconds after Ferry's first screen is up, so
  they don't slow it down (straight away when the TV starts Ferry in the background).
- **MQTT** reconnects 1, 2, 5, then every 15 seconds after losing the broker, and at once when the network
  comes back. `online` is repeated every minute.
- App data copied from another box (adb, cloned install) is detected and given its own device identity, so
  two boxes never appear as one device in HA. Use Backup & sync to copy settings instead.
- Streams that ExoPlayer can't decode (rare TS muxing, some AC3 on cheap boxes) will need the planned libVLC fallback.
- Credentials are stored in app-private storage, not encrypted; fine for a home TV, revisit before sharing builds.
