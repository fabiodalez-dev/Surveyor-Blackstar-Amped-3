<div align="center">
  <img src="docs/brand/banner.jpg" alt="Surveyor" width="100%"/>
</div>

# Surveyor (Blackstar AMPED 3 Controller)

**Surveyor** is an open-source, mobile-first alternative to the official Blackstar "Architect" desktop software, specifically reverse-engineered and built for the **Blackstar AMPED 3** 100W pedal.

Born out of the frustration of needing a desktop PC to modify CabRig settings or deep EQ parameters, Surveyor gives you full USB-OTG control of your amplifier directly from your Android phone or tablet.

<div align="center">
  <img src="docs/screen_amp.png" width="700" alt="Amp Controls"/><br><br>
  <img src="docs/screen_cab.png" width="700" alt="CabRig Settings"/><br><br>
  <img src="docs/screen_presets.png" width="700" alt="Preset Library"/><br><br>
  <img src="docs/screen_ir.png" width="700" alt="Impulse response converted into a cabinet profile"/>
</div>

---

## 🎸 Features

- **Built to be read on stage:** values are set in large tabular figures, the controls are drag-only so a brush against the screen cannot slam your gain to maximum, and the gain fader glows from yellow to red as it climbs. The cabinet panel draws the cabinet you have selected, so a 2x12 looks like a 2x12.
- **No Desktop PC Required:** Connect your Android device directly to the AMPED over USB-OTG. The app reads the amp's actual state on connect and re-reads it after every write, so the controls show hardware values instead of assumed ones. Round-trip latency has not been measured, and not every physical knob reports its movement on its own, so a manual resync covers that case.
- **CabRig DSP Protocol Decoded:** Surveyor ships all 288 factory CabRig DSP profiles, extracted from captures of my own unit and validated against both checksum layers. I decoded the 260-byte payload format itself: it is a 16-section recursive filter cascade described by 65 float32 values, not a convolution of a stored impulse response.
- **Cabinet profiles from an impulse response:** convert a WAV IR into the pedal's own cabinet format, on the phone, and listen to it. The fit keeps the pole bank of a factory cabinet, so a converted profile is exactly as stable as one Blackstar ships; nothing is sent unless it sits inside the envelope of the factory library, the first audition happens with the cabinet level at minimum, and one control puts the factory cabinet back. Writing one into a permanent slot is a separate, confirmed step, and only for profiles on a factory pole bank: the high-fidelity ones, whose poles are moved, can be auditioned but not stored until they have been tried on the pedal. The reasoning, the limits and their provenance are in [docs/CUSTOM_PROFILES.md](docs/CUSTOM_PROFILES.md).
- **Cabinets made from cabinets:** the lab blends two factory cabinets on one fader (as a mixer sums them, or by energy so nothing cancels), blends two microphones or on/off axis, tilts, shelves, peaks and resizes the box, draws the target before fitting it, and keeps the recipe with the result so it can be reopened. The CabRig page draws the response of any factory choice, compares it with another cabinet, all six microphones or the other axis, describes it in numbers, lists the nearest factory cabinets, and filters the list by size, origin and build, with favourites and recents one tap away.
- **136 extra cabinets shipped:** 128 fitted from impulse responses and 8 designed from the factory library, chosen as a varied sample rather than a catalogue: Mesa Boogie, Marshall and Fender in front (Rectifier and Road King 4x12s, Lone Star, 1960A/B/TV with Greenbacks, V30s, G12-65s and Fane speakers, Twin Reverb with Oxfords, Deluxe Reverb, tweed Bassman 2x15), then Orange, Vox, Bogner, ENGL, EVH, Friedman, Two-Rock, Hiwatt, Roland and a pair of Ampeg bass cabinets. 64 come from the most-favourited cabinet IRs on Tone3000, 21 from CC0 packs, the rest from a local collection. The list filters by brand, style, microphone, source and text. Each entry carries its origin, fit error per band and pole bank; what is shipped is the fitted filter, never the original file. Credits and method in [docs/CAB_LIBRARY.md](docs/CAB_LIBRARY.md).
- **IR conversion with choices:** channel of a stereo file, length used, pole bank picked by hand or automatically among the 24 nearest factory responses, or by trying all 285, reconversion of the last file without the picker, batch conversion of several WAVs, the nearest factory cabinet to any IR, and the error split into lows, mids and highs. Profiles can be renamed, annotated, starred, duplicated, exported one by one as a shareable file and imported back, sorted and filtered, and auditioned A/B.
- **Optional volume levelling:** Blackstar's cabinets all carry the same energy, but the ear hears the bright ones as louder, by about 6 dB from the darkest to the brightest. With "Level the volume across cabinets" turned on (it is off by default), loading a cabinet turns the Cabinet Level down by the amount the louder cabinets need, so every factory choice lands within one level step of the quietest one. It only ever turns down, never above the level you set: the level drops before a louder cabinet is sent and rises back only after a quieter one is in place. The loudness is estimated from the modelled response (pink noise through BS.1770 K-weighting), not measured on the pedal; auditions still start at the minimum level.
- **On stage:** setlists or a grid of large tiles, a boost button for solos, and a footswitch: a Bluetooth pedal that pairs as a keyboard (arrows, page keys, space, B for the boost) or a MIDI one (Program Change picks a song, CC 80 next, CC 81 back, CC 82 boost). A press while the pedal is busy is queued, not lost; if the cable is pulled the screen says so and loads the song again on reconnection. The lock blocks Exit and the Back key.
- **Guitar and room corrections:** offsets for the guitar in your hands and for tonight's room, added on top of every preset you load without changing it.
- **Offline research tools:** `tools/cabrig_dsp.py` decodes, alters and re-encodes profiles without ever opening the USB device, `tools/safety_envelope.py` recomputes the limits used by the app from the shipped library, and `tools/loudness.py` recomputes the loudness estimate and the levelling corrections.
- **Deep Parameter Control:** Access DSP parameters that the pedal itself does not expose, including the Cabinet and Room levels in real decibels, with the parameter map verified against the hardware rather than assumed ([docs/PROTOCOL_VERIFICATION.md](docs/PROTOCOL_VERIFICATION.md)). The Low-Cut and High-Cut controls are shown in approximate hertz rather than as raw 0-255 values; Architect itself displays only a 0-10 position, so those figures are an estimate and are printed with a leading `~`.
- **Guarded Preset Management:** The hardware slot saving sequence is documented and exercised. Before writing, Surveyor reads the destination slot and fsyncs a local backup; after writing it waits for the acknowledgement, rereads the slot and compares name and data, and reports an explicit unconfirmed-save status if any of those steps fails. Current coverage and its limits are in [docs/STORAGE_VERIFICATION.md](docs/STORAGE_VERIFICATION.md): CabRig verification covers all 84 bytes, AMP verification covers all fifteen bytes of the stored format (knobs, boost position, reverb character, valve response, the three voices), and a power-cycle retention test is still pending. The previous content of an AMP slot can be put back from its backup, and swapping two slots undoes itself if it fails halfway. Both were tested against a simulated pedal, not yet on the hardware.

---

## 🛠️ The Reverse Engineering Journey (Protocol Documentation)

The AMPED 3 uses a proprietary chunked USB HID protocol. Through packet capture and custom Python tools, the project reconstructs the messages needed by the controller.

This section outlines the reverse-engineered USB HID communication protocol for the Blackstar AMPED 3 pedal, primarily interacting via firmware version 1.03 as sniffed from Architect 2.1.3.

### Overview

The AMPED 3 uses 64-byte USB HID reports (VID `27d4`, PID `0072`).
Communication consists of:
- **`0x16` Commands:** Standard Amplifier parameters (Gain, EQ, ISF, Master).
- **`0xa9` Commands:** CabRig individual parameters (Cut filters, Room levels).
- **`0xaa`, `0xab`, `0xac` Commands:** Bulk IR/DSP profile transfers for Cabinets and Microphones.

### Core Message Structure

A standard parameter set command is formatted as follows:
`[CMD] [OFFSET_LOW] [OFFSET_HIGH] [COUNT] [VALUE_1] ... [VALUE_N] [PADDED_ZEROS]`

Example for setting an AMP parameter:
`16 00 00 01 7F` -> Command `16` (Amp), Offset `00` (Gain), Count `1`, Value `7F` (127).

Example for setting a CAB parameter:
`a9 39 00 01 7F` -> Command `a9` (CabRig), Offset `39` (57 = Room Level), Count `1`, Value `7F` (127).

### Amp Parameters (`0x16`)

These are the continuous parameters of the 52-byte live AMP block, each a single byte from `0x00` (0) to `0x7f` (127). Some correspond to a physical knob, others exist only in Architect:

| Offset (Dec) | Offset (Hex) | Parameter Name  | Range |
|--------------|--------------|-----------------|-------|
| 0            | 0x00         | Gain            | 0-127 |
| 1            | 0x01         | Preamp Volume   | 0-127 |
| 2            | 0x02         | Boost Level     | 0-127 |
| 3            | 0x03         | Reverb Level    | 0-127 |
| 4            | 0x04         | Bass            | 0-127 |
| 5            | 0x05         | Middle          | 0-127 |
| 6            | 0x06         | Treble          | 0-127 |
| 7            | 0x07         | ISF             | 0-127 |
| 8            | 0x08         | Presence        | 0-127 |
| 9            | 0x09         | Master Volume   | 0-127 |

All ten were **verified on the hardware on 20 September 2026** by reading the ten knob values Architect displays and matching them against the pedal's own 52-byte live block: each knob was compatible with exactly one offset, with every residual below half a step, and nothing was written to the amp to establish it. The method and the residuals are in [docs/PROTOCOL_VERIFICATION.md](docs/PROTOCOL_VERIFICATION.md).

Switch offsets, each confirmed against what Architect showed at the same moment:

| Offset (Dec) | Offset (Hex) | Parameter        | Observed values |
|--------------|--------------|------------------|-----------------|
| 21           | 0x15         | Power            | 1 = 100 W, 3 = 20 W, 2 = 1 W, all three read off Architect's own control |
| 22           | 0x16         | Response (valve) | 1 = 6L6, 2 = EL84, 3 = EL34 |
| 24           | 0x18         | Boost Position   | 0 = Post, 1 = Pre |
| 25           | 0x19         | Reverb Character | 0 = Light, 1 = Dark |
| 26           | 0x1a         | Clean Voice      | 0 = Bright, 1 = Warm |
| 27           | 0x1b         | Crunch Voice     | 0 = Super Crunch, 1 = Crunch |
| 28           | 0x1c         | OD Voice         | 0 = OD2, 1 = OD1 |
| 32           | 0x20         | Channel + boost  | Bit 6 (64) is Boost, writable and verified. The low bits track the channel; 1, 8 and 32 were all observed and the encoding is not settled |
| 33           | 0x21         | Reverb on/off    | 0 or 1 |

Power is now exposed in the UI, its three values having been read off Architect one step at a time. Offsets 10, 23, 40 and 41 hold unidentified state; 32 and 41 ignore writes and report values of the amp's own choosing. Preset import restores the continuous parameters, response and the two character switches, and skips channel/voice selection — the code says so explicitly rather than pretending otherwise.

### CabRig DSP Format & Custom IRs (`0xaa` Bulk Transfers)

CabRig is handled entirely differently from standard Amp parameters. By capturing the USB traffic of my own unit and disassembling the coefficient routine of the JUCE-based Architect binary, I reconstructed the CabRig DSP format.

**The most significant discovery is that CabRig does NOT use conventional WAV Impulse Responses (IR) or long FIR convolution.**

Instead, Architect generates a highly optimized **260-byte DSP coefficient profile** for each cabinet/microphone/axis choice. It sends this to the amp via a bulk transfer of one `0xaa` header plus five `0xac` chunks. Every report is 64 bytes and carries a big-endian **CRC-16/XMODEM** of its own payload in bytes 1-2 and that payload's length in byte 3, with data from byte 4. The header additionally carries the CRC of the reassembled 260 bytes in little-endian order, the length 260, and the chunk count 5. All 288 captured profiles pass both levels.

#### The 65-Float Biquad Cascade
The 260-byte payload consists entirely of **65 little-endian float32 values**:
- 1 direct coefficient (gain/scaling).
- 16 compact second-order recursive-filter sections (IIR Biquads) (16 sections × 4 floats = 64 floats).

This is consistent with the pedal's low latency: sixteen biquads in cascade approximate the magnitude response and the resonances of a cabinet for a small fraction of the cost of a convolution, and give up the long room tail in exchange. Supporting evidence from the binary: it contains `DSP_BLOCK_BiquadFilter_init`, `DSP_Block_BiquadFilter.c` and `CabRigCoeffsBase`, and the disassembled conversion routine caps at sixteen sections of four input floats each.

#### Custom profiles from an IR (experimental)

The pedal has no convolution engine, so there is no such thing as uploading a WAV to it. What the decoded format makes possible is computing a cabinet's worth of coefficients yourself, which is the useful half of the same wish. The approach is plain system identification against a fixed pole bank:

1. Start from a factory profile and keep its denominators, which are the part that determines stability.
2. Transform the target WAV impulse response and solve, by complex least squares, for the 33 real numerator weights: one direct term plus two per section.
3. Re-derive the poles from the quantised float32 result and refuse to emit anything whose poles left the unit circle.
4. Rebuild both checksum layers so the amp accepts the packet.

Since v1.5.0 the app does all four steps on the phone. Import a WAV from the CabRig page and it fits the response onto the cabinet currently loaded, reports the deviation from the source in dB, draws the modelled response over the cabinet it started from, and lets you name and keep the result. `tools/cabrig_dsp.py` does the same offline for research and never opens the USB device.

Because step 1 never touches the denominators, a fitted profile has bit for bit the poles of a profile the pedal already plays: its stability is inherited, not argued. That is a statement about the filter, not about how it sounds. Everything else is guarded by a set of limits taken from the factory library itself, each one the extreme reached across the 285 non-marginal profiles: peak gain, DC and infrasonic content, ultrasonic content, worst-case gain, energy, ringing time, tail decay, section cancellation, and the difference between a float32 and a float64 recursion. Nothing generated is allowed to do what the shipped data does not already do, and nothing is sent to the pedal unless it passes. A profile fitted from a factory cabinet's own impulse response reproduces it to better than 0.25 dB.

Loading a profile writes the live DSP only; writing one of the three CabRig slots is a separate step that asks for confirmation, backs the slot up first, rereads it afterwards, and refuses any profile whose poles are not a factory bank. Before anything goes out the app writes the live state, the factory payload for the cabinet in use and the cabinet level to disk, drops the level to its minimum for the first listen, and keeps one control on screen that puts the factory cabinet back. [docs/CUSTOM_PROFILES.md](docs/CUSTOM_PROFILES.md) has the threat model, the limits with their provenance, the fitting algorithm and the recovery procedure.

What is still not established: the 48 kHz sample rate is an assumption, not a rate read off the hardware, and the section ordering, summation topology and gain normalisation are inferred from the disassembly and the payload layout rather than confirmed by a measured sweep, so every curve the app draws is modelled rather than measured. A pole bank borrowed from one cabinet also cannot represent an arbitrary long-delay impulse response however well the numerators are solved, so this suits cabinet and EQ curves, not reverb tails.

The checked-in `cab_profiles.json` contains the complete factory 24 × 6 × 2 matrix (288 choices, 276 distinct payloads, since a few choices intentionally share data).

However, some specific post-EQ parameters can be manipulated individually via `0xa9` without a bulk transfer:

| Offset (Dec) | Offset (Hex) | Parameter Name     | Range   | Notes |
|--------------|--------------|--------------------|---------|-------|
| 57           | 0x39         | Room Level         | 0-127   | Maxes out at 0x7F! |
| 3            | 0x03         | Cabinet Level      | 0-127   | dB = raw x 24 / 127 - 12, calibrated against Architect's readout |
| 65           | 0x41         | Master Level       | 0-255   | A non-linear fader taper reaching -INF; not calibrated, shown raw |
| 66           | 0x42         | Low-Cut Toggle     | 0-1     | 0 = Off, 1 = On |
| 67           | 0x43         | **Low-Cut Frequency**  | 0-255   | Rises with the value; the hertz the app prints are an uncalibrated estimate |
| 70, 73, 77, 81 | –          | EQ Low, Low Mids, High Mids, High | 0-255 | dB = (raw − 127.5) / 12.75, which reproduces all four Architect readouts |
| 82           | 0x52         | High-Cut Toggle    | 0-1     | 0 = Off, 1 = On |
| 83           | 0x53         | **High-Cut Frequency** | 0-255   | Falls as the cut gets more aggressive; same estimate caveat |

*The two cut frequencies were swapped in this document and in the app until 20 September 2026: the control labelled Low-Cut wrote offset 83. Moving one Architect control at a time with the traffic captured showed which is which, and the factory EQ presets agree — "Cocked Wah" keeps only midrange with 67 at 255 and 83 at 17. Architect never displays a frequency, only a 0-10 knob position, so the hertz values shown in the app are a plausible mapping, not a measured one.*

*Observed behaviour: the Room Level offset (57) stops responding above 127 (`0x7F`) even though the field is a byte, so Surveyor clamps it there rather than sending values the DSP ignores.*

### Hardware Interaction & Slot Switching
To change channels (slots), send `0x11` (Amp slots) or `0x01` (Cab slots) encapsulated in a `0x02` (System) command:
- `02 11 01 00` -> Recall AMP Slot 1 (Clean). Verified independently: after sending it for slot 2 the live parameters became exactly that slot's stored bytes, while Master stayed put because the 15-byte stored format does not include it. That format is bytes 0-8 of the live block in order, then boost position, reverb character, valve response and the clean, crunch and OD voices; power, Master, reverb on/off and the boost bit are not stored (mapped by real saves on 2026-09-28, see docs/PROTOCOL_VERIFICATION.md).
- `02 01 02 00` -> Change to CAB Slot 2. Verified independently of Architect by `tools/verify_slot_storage.py` on 2026-09-20: each of the three CabRig slots, recalled this way, produced a live block identical to its stored 84 bytes.

Architect pads these reports with an uninitialised tail beyond the declared length. Do not copy those bytes: send zero padding.

---

## 🚀 Installation

1. Go to the **[Releases](../../releases/latest)** page on this GitHub repository.
2. Download the latest `Surveyor-vX.X.X.apk` file directly to your Android device.
3. Open the downloaded APK and tap **Install** (you may need to allow "Install from Unknown Sources" in your Android settings).
4. Connect your AMPED 3 pedal to your phone using a USB-C OTG cable.
5. Open Surveyor and grant USB permissions when prompted. You're ready to rock!

*(For developers: You can clone this repository and build it locally using Android Studio and `./gradlew assembleDebug`. Signed releases: [docs/RELEASE.md](docs/RELEASE.md)).*

---

## ⚠️ Disclaimer

*Surveyor is an independent, community-driven project and is in no way affiliated with, endorsed by, or supported by Blackstar Amplification. Use at your own risk.*
