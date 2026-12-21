### Surveyor v1.10.0 — a toolkit for playing, not only for loading cabinets

Until now Surveyor was mostly a way to put cabinets into the AMPED 3. This release adds what happens around that: converting your own impulse responses more faithfully, hearing and comparing them on the phone, measuring a real cabinet, and playing a gig from a setlist.

#### Conversion you can judge

The nearest pole bank (AUTO) is now the default. Every conversion ends with a fidelity rating measured in third-octave bands — excellent, good, fair or poor — so you know how close the pedal will get to the file before you write it to a slot. An optional high-fidelity fit moves the poles too; it is checked on its own and falls back to the ordinary fit when it is not better.

Surveyor now reads WAV in its extensible and 64-bit float forms, AIFF and AIFF-C, FLAC, and ZIP packs. Files can be opened straight from other apps with Share or Open with. When a file would not be safe to load, the reasons are listed, in English or Italian following the app language.

#### Listening and comparing on the phone

The cabinet lab can blend any sources: factory cabinets, the shipped library and your own profiles. A word assistant turns "boomy", "fizzy" or "boxy" into a concrete correction, and tone match proposes one from a reference recording. Find similar looks across the whole library, and one curve shows cabinet, EQ and cuts together.

You can preview a cabinet on the phone with a synthetic riff or your own DI track, and compare two of them in a blind A/B at matched loudness.

#### Measuring

A sweep measurement captures a real cabinet through the phone's microphone, or checks the pedal's line output against the model Surveyor expects.

#### On stage

Stage mode shows one song at a time from a setlist, with large controls and a lock. It can be driven from a keyboard, a Bluetooth page turner or a MIDI footswitch. Undo and A/B snapshots let you go back; per-guitar offset profiles adjust a preset for the guitar you pick up.

#### Library and sharing

Presets can live in folders and carry notes; deleting one can be undone. A slot manager swaps AMP slots after taking a backup. A cabinet profile can be shared as a surveyor:// link or a QR code. Anything that arrives from another app or a link waits for your confirmation and names what would be imported; a link carries a single cabinet profile only, never presets or backups.

New users get a short guide on first launch, the language choice is remembered, and the demo can be tried from the app without a pedal. Other Blackstar models are recognised and logged, though only the AMPED 3 is supported.

#### Checked before release

132 unit tests and lint with no errors. The app was tried on the emulator in English and Italian: the guide, the assistant, a lab build, conversions (including a FLAC that is correctly refused), saving profiles, presets and setlists in the demo, stage mode and its lock, the QR code, link imports and the sweep measurement. It has not yet been tried on the AMPED 3 itself: the high-fidelity fit, the AMP slot swap, the matched A/B and the line-output check are the parts that most need a real pedal. The slot swap saves both slots to the phone before its first write and reads each slot back after writing it.

**Download `Surveyor-v1.10.0.apk` below to install.**
