---
name: never-git-push
description: Never git push (any form, incl. force/mirror) without Buzz's explicit permission; "pls push" counts as permission
metadata:
  type: feedback
---

Never run `git push` in any form — a normal push, `--force`, `--mirror`, or via a helper script — without Buzz's
explicit permission for that push. A direct request such as "pls push" is that permission.

**Why:** Buzz, 2026-09-06, in capitals: "NEVER EVER use 'git push' in any form", said while a history rewrite was
being prepared whose natural next step would have been a force-push to his private GitHub remote (`davidbuzz`).
Relaxed by Buzz on 2026-10-11 to "never push without explicit permission", after a "pls push" was refused under the
old wording ("'pls push' - this is permission").

**How to apply:** After a commit or a history rewrite, stop at the local repo and tell Buzz the exact command (e.g.
`git push davidbuzz main`). Push only when he explicitly asks for it; permission covers that push, not later ones.
A force-push or anything that rewrites the remote's history still needs its own explicit go-ahead. See also
[[commit-hygiene]] and [[no-edits-outside-project]].
