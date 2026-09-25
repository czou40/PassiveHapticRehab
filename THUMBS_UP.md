# Thumbs-up gesture recognition (Unity / MediaPipe)

Adds "thumbs up" detection on top of the existing MediaPipe hand tracking, so games
that sit the tablet far from the user can accept a thumbs-up in place of a touch on
screen.

Branch: `jh-thumbs-up`
Code: `UnityGame/Assets/Scripts/ThumbsUpDetector.cs`

## How it works

`mediapipe_hand_tracking_main.py` sends **world** landmarks (3D, meters) per hand over
UDP port 7777 into `DataReceiver.LeftHandPositions` / `RightHandPositions`.

`ThumbsUpMath.IsThumbsUp(lm)` checks the gesture using only *ratios of distances and
angles within the hand itself*, so it does not depend on camera mirroring, handedness
labels, or the y-axis sign (unlike the 2D "thumb tip has smaller y than PIP"
heuristic). The checks are:

1. **Four fingers folded** — for index/middle/ring/pinky, the MCP–PIP–tip joint angle
   at the PIP is below 135°, i.e. `dot(normalize(pip - mcp), normalize(tip - pip)) >
   foldDotThreshold` (default −0.707 = cos 135°). A straight finger measures ≈ 180°
   (dot ≈ −1); a fist curling toward the camera ≈ 90–115° (dot ≈ 0 to −0.4); a fist
   curling in the visible plane is even more acute. (The 3D analogue of "tip below its
   PIP" in image space. Straight-line tip→MCP distances are *not* a reliable fold test
   in 3D because a curled tip can sit farther from the MCP than the PIP is.)
2. **Thumb extended away from the hand** — `dist(thumbTip, indexMCP) >
   thumbExtensionMargin * dist(thumbIp, indexMCP)` (the optional rule from the 2D
   reference). Plus the thumb tip must be beyond its own IP joint.
3. **Thumb past the knuckle line** — the thumb tip lies beyond the MCP knuckle line
   along the hand's own forward axis (wrist → middle MCP). This rejects a thumbs-
   down (thumb points back toward the fist) even though the other checks pass.

All thresholds are ratios, so they are scale-invariant (hand close to or far from the
camera) and identical for left/right hands.

## The MonoBehaviour: `ThumbsUpDetector`

`ThumbsUpDetector` wraps the per-frame test with temporal filtering:

- `requireSeconds` (0.25 s): the gesture must be held before `IsThumbsUp` goes true.
- `gapToleranceMs` (100 ms): momentary per-frame detection drops don't reset the hold
  timer (MediaPipe landmarks flicker; one bad frame shouldn't kill a real gesture).
- `releaseSeconds` (0.2 s): hysteresis before it goes false.
- `cooldownSeconds` (1.5 s): a held thumbs-up fires `OnThumbsUp` only once.
- `staleDataMs` (250 ms): hand data older than this = no hand.
- `hand`: `Left` / `Right` / `Any` (existing game scripts mostly read the left hand).

## Wiring it into a scene (example)

1. Add a `ThumbsUpDetector` component to any GameObject in the scene (it finds the
   `DataReceiver` via `GameManager.Instance`).
2. Subscribe in the object that owns the button:

```csharp
ThumbsUpDetector detector;

void Start()
{
    detector = FindObjectOfType<ThumbsUpDetector>();
    detector.OnThumbsUp += () => JumpToNextRound(); // same method the button calls
}
```

3. Optionally make the on-screen button pulse when `detector.IsThumbsUp` is true.

If `debugLog` is on, the console prints `[ThumbsUp] raw=... fingersFolded=...
thumbAway=... thumbExtended=... thumbPastKnuckles=...` about once per second while a
hand is visible — make a thumbs-up and thumbs-down in front of the camera and tune the
three margins until up passes and down fails.

## Known limitations / next steps

- Assumes the tracked hand is roughly a fist with one extended thumb; sideways "L"
  shapes where the index finger is half-open can pass check 1 if the index tip stays
  close to its MCP.
- A finger half-open at its PIP (≈30° flexion, joint angle ≈150°) still counts as
  extended and rejects the gesture. If real users do loose-fist thumbs-ups, raise
  `foldDotThreshold` toward −0.5 (≈120° joint angle) — tune against the console log.
- Verified numerically against synthetic hands (thumbs-up passes with up to 4 mm
  landmark noise; thumbs-down, fist, open hand, L-shape, and pointing all rejected),
  but real camera tuning still needs to happen in Unity with `debugLog` on.
- Not yet wired into any specific scene/game — this PR sets up the detector only.
- Consider adding a debug gizmo (draw the knuckle line + thumb vector in the
  `HandVisualizer`-style overlay) if tuning by console log is awkward.
