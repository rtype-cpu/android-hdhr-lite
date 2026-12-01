# What the app is made from

| Part | What | Version | Licence |
|---|---|---|---|
| The player | [AndroidX Media3](https://github.com/androidx/media) (`media3-exoplayer` and the libraries it brings with it), built into the app | 1.4.1 | Apache License 2.0 |
| Everything else in the app | This project's own code | | MIT (see [LICENSE](LICENSE)) |

Nothing of Silicondust's is included. The app talks to an HDHomeRun over its documented HTTP interface and
its discovery protocol, and asks Silicondust's guide service for programme titles and channel logos. The
logos are fetched from their server while the app runs; they are kept on the device for a week and are
not part of this project.

The teletext subtitle reader follows the published standards (ISO/IEC 13818-1, EN 300 472, ETS 300 706),
and the reader of the broadcast's programme guide follows ISO/IEC 13818-1 and EN 300 468; they contain no
code from other projects.

The Apache License 2.0 asks that its text accompany what is given out: it is in
[licenses/Apache-2.0.txt](licenses/Apache-2.0.txt).
