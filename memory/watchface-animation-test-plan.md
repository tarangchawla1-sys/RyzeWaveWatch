---
name: watchface-animation-test-plan
description: "Plan to test whether a watch-face element's animationTime auto-plays its frames (for bouncing-DVD style movement)"
metadata: 
  node_type: memory
  type: project
  originSessionId: a8cfe5ce-cab3-47da-bf23-26c8acc106be
  modified: 2026-09-21T14:35:24.505Z
---

Testing on 2026-09-23 whether the watch face format supports free "moving parts" (e.g. a bouncing-DVD
logo), asked by Buzz 2026-09-22.

What we already know about movement on this face format:
- The only firmware-driven motion is (a) hands (types 1/2/3) which the firmware **rotates** by the
  current time, and (b) multi-frame elements (reference types 4,5,15,33,63–66, all animationCnt=14)
  where the firmware **selects one frame by a DATA value** (hour/minute digit, battery %, weekday) and
  draws it at a fixed spot. Element (x,y) is static in the file; there is no "translate over time"
  primitive, and we cannot run our own code on the watch (closed renderer, no firmware access — see
  [[ota-firmware-access]]).

The untested lever: the `animationTime` field (2 bytes at directory offset 14, `animationCnt` byte at
16). It was **0 on every element of the reference face**. The vendor app only copies these bytes; the
firmware interprets them. Hypothesis: an element with animationCnt>1 and animationTime>0 may
**auto-play its frames on a timer** and loop → a pre-baked looping animation (bake the bounce path as N
frames, each drawing the logo one step over).

Test plan (`tools/png2face.py`): build a test face where a large/full-screen element has N frames, each
drawing a bright dot at a stepped position, with animationTime set (e.g. 200–1000 ms). Upload, watch
for auto-play. **Caveat:** the known multi-frame types are data-driven, not timer-driven, so the test
must probe whether *any* type auto-plays on animationTime — try a spare/unused type code, not a digit
type. Limits if it works: fixed frame count (reference max seen = 14; true max unknown), so motion is a
looping pre-baked path, not open-ended. Low risk: a bad face just renders wrong and Buzz switches back.
Related: [[ryze-wave-project]].
