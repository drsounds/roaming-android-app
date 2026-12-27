---
sidebar_position: 5
title: Body and finger tracking
---

# Body and finger tracking

An optional mode that follows the whole body, both hands and every finger with the front camera, and sends the values for every camera picture. Use it when discrete motions aren't enough: to play an instrument in the air, steer with a hand, or drive an avatar. It reads the body and hands the same way as [Thereminen](https://github.com/drsounds/thereminen) and [Spacemin](https://github.com/drsounds/spacemin-vst).

The player turns it on with the **Body and finger tracking** switch. It works alone or next to the step sensor and camera inputs, whose [`MOTION` events](./broadcast.md) don't change.

| | |
| --- | --- |
| **Action** | `se.spacify.app.roaming.event.BODY` |
| **Sent** | for every analyzed camera picture (up to about 30 a second, depending on the phone) while a body or hand is in view, and once when nobody is any more |
| **Permission needed to receive** | none |

Register a receiver the same way as for [the broadcast](./broadcast.md#receiving-on-android-8-and-later). If your receiver can't keep up, Android replaces a waiting broadcast with the newest one, so you may miss pictures but never fall behind. For the lowest delay, use the [bound service](#low-latency-connection).

## Extras

All directions are from the **player's** point of view. When a part isn't in view, its `_present` extra is `false` and its other extras are missing.

### Hands

Each hand has these extras, with the prefix `left_hand_` or `right_hand_` (the player's real left and right hand):

| Extra | Type | Meaning |
| --- | --- | --- |
| `_present` | boolean | The hand is in view |
| `_x`, `_y`, `_z` | float | Middle of the palm in metres from the camera: x right, y up, z forward. A hand half a metre in front of the phone has z = -0.5 |
| `_screen_x`, `_screen_y` | float | Middle of the palm in the mirrored picture, `0` to `1` from the lower left corner |
| `_pinch` | float | `0` thumb and index fingertip apart, `1` touching |
| `_tilt` | float | `0` hand upright, `1` lying on its side |
| `_fist` | boolean | All four fingers are bent |
| `_finger` | String | The finger bent last: `index`, `middle`, `ring`, `little`, or `none` (also for a fist) |
| `_thumb`, `_index`, `_middle`, `_ring`, `_little` | float | How far each finger is bent: `0` straight, `1` folded back on itself. Above about `0.42` a finger counts as bent. The thumb bends much less than the others |
| `_landmarks` | float[63] | x, y, z of the hand's [21 points](https://developers.google.com/edge/mediapipe/solutions/vision/hand_landmarker), in metres like `_x`, `_y`, `_z` |

### Body

| Extra | Type | Meaning |
| --- | --- | --- |
| `body_present` | boolean | The shoulders are in view |
| `body_height` | float | Height of the leading hand (the one that moves most, or the higher one at rest): about `0` at the feet, `1` stretched above the head |
| `body_speed` | float | How fast the body moves, in its own torso lengths a second, `0` to `5` |
| `body_away` | float | `0` facing the camera, `0.5` side on, `1` with the back to it |
| `body_posture` | String | `standing`, `bending`, `sitting` or `lying` |
| `body_activity` | String | One word for all of it: `still`, `moving`, `walking`, `turned`, `bending`, `sitting` or `lying` |
| `body_walking` | boolean | The feet are walking |
| `body_steps` | int | Steps counted since tracking started. Compare it with the last value you got |
| `body_landmarks` | float[132] | x, y, z, likelihood of the body's [33 points](https://developers.google.com/ml-kit/vision/pose-detection). x and y are `0` to `1` in the mirrored picture from the lower left corner (outside that range when guessed beyond the picture), z is forward from the hips in picture widths |

### Common

| Extra | Type | Meaning |
| --- | --- | --- |
| `data` | String (JSON) | The values above without the landmarks: `{ "body": {...}, "left_hand": {...}, "right_hand": {...}, "timestamp", "source" }`. Names are without prefix (`"pinch"`), and a part that isn't in view is `null` |
| `timestamp`, `sent_at` | long | `SystemClock.elapsedRealtime()` in ms when the picture was read and when Roaming sent it |
| `source` | String | `camera` |

## Example: a theremin

```kotlin
val receiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // The right hand's place sets the pitch, the left hand's height the volume.
        if (intent.getBooleanExtra("right_hand_present", false)) {
            synth.pitch = intent.getFloatExtra("right_hand_screen_x", 0f)
            synth.vibrato = intent.getFloatExtra("right_hand_pinch", 0f)
        }
        synth.volume = intent.getFloatExtra("left_hand_screen_y", 0f) // 0 when the hand is gone
        when (intent.getStringExtra("left_hand_finger")) {
            "index" -> synth.playRiff(0)
            "middle" -> synth.playRiff(1)
        }
    }
}
ContextCompat.registerReceiver(
    context, receiver,
    IntentFilter("se.spacify.app.roaming.event.BODY"),
    ContextCompat.RECEIVER_EXPORTED,
)
```

## Low-latency connection

Apps bound to Roaming's [motion service](./low-latency.md) get the same extras in message `102`. Ask for it by setting `arg1 = 1` when you register:

```kotlin
Message.obtain(null, MSG_REGISTER, /* arg1 = FLAG_BODY */ 1, 0).apply { replyTo = incoming }
```

## Good to know

- **Distance**: fingers need the hands within about 1.5 m of the phone. Further away only the body is found. Stand back far enough for the feet to be in view to get steps and postures.
- **Left or right**: with the wrists of the body in view, they decide which hand is which. Otherwise Roaming goes by where each hand was a moment ago, and by the hand model for a new hand.
- **Smoothing**: hands are smoothed a little when still and hardly at all when they move quickly.
- **Load**: a second model runs on every picture, which uses more battery, and on slower phones gives fewer pictures a second, also for the camera's `MOTION` events.
- **Depth** (`z`) comes from how big the palm looks and is the least exact value.
