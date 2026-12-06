# SplitMate Firestore Data Model (Step 4)

All monetary amounts are stored as integer paise (`int` / `Long`). Every write stamps `updatedAt` (or `claimedAt`) with Firestore `serverTimestamp()`. In Step 4, Firestore runs in parallel with the existing `ntfy.sh` relay (dual transport) and supports full trip restore, join-by-code, join-code backfill, and leaving/removal.

## Top-level collections

- `users/{uid}`
  - `displayName`: string
  - `phone10`: string (10-digit Indian phone number, self-declared)
  - `avatarSeed`: string
  - `upiId`: string
  - `updatedAt`: server timestamp
- `phoneClaims/{phone10}`
  - `uid`: string (first claimant wins; phone number is self-declared, not SMS-verified)
  - `claimedAt`: server timestamp
- `joinCodes/{code6}`
  - `groupId`: string (6-char Crockford-style join code `[2-9A-HJ-NP-Z]{6}`)
  - `createdAt`: server timestamp
- `groups/{gid}`
  - `name`: string
  - `currencyCode`: string (e.g. `"INR"`)
  - `createdByUid`: string (immutable after create)
  - `joinCode6`: string (`[2-9A-HJ-NP-Z]{6}`, immutable to non-organizers)
  - `memberUids`: array of string UIDs (every active member's Firebase UID)
  - `organizerUids`: array of string UIDs (always non-empty subset of `memberUids`)
  - `joinProof`: string (the last 6-char code used when a member self-joins)
  - `closed`: optional boolean (`true` when a sole member leaves/closes the trip, preventing restore)
  - `updatedAt`: server timestamp
- `invites/{phone10}/groups/{gid}`
  - `groupName`: string
  - `inviterName`: string
  - `joinCode6`: string (must match `groups/{gid}.joinCode6`)
  - `createdAt`: server timestamp

## Attach, restore, join, leave, and backfill flows (Step 2 + Step 4)

When signed in, each non-demo local group automatically attaches to `groups/{gid}`:
1. Attempt self-join (`update` with `memberUids: arrayUnion(uid)`, `joinProof: joinCode6`, `updatedAt: serverTimestamp()`).
2. If the group doc does not exist yet (for an existing local trip, never on a join-only flow), create `groups/{gid}` with the signed-in user as sole member and organizer (and best-effort create `joinCodes/{joinCode6}`).
3. Attach four real-time snapshot listeners (`members`, `expenses`, `settlements`, `extras`) with `MetadataChanges.INCLUDE`. Records are read/written only when all four listeners hold server-confirmed (`!isFromCache`) snapshots.
4. **Join-code backfill:** Once per process per group, when attach succeeds or listening starts for a cached group, check `joinCodes/{joinCode6}` on the server and create it if missing so existing trips become joinable by code.

Additional Step 4 flows:
- **Restore on new phone / reinstall:** Queries `groups` where `memberUids array-contains uid`, skipping `closed == true` and any group in the local pending-leave queue. Discovered trips not yet on the phone are attached in join-only mode (`tryJoin` only, never `tryCreate`) and synced into Room if not locally tombstoned as removed.
- **Join by code:** Looks up `joinCodes/{code6}` in Firestore when no `ntfy` code pointer exists, joins the resolved `groups/{gid}` in join-only mode, and pulls the Firestore snapshot into the local merge.
- **Leave / organizer removal:** Persists a per-UID pending-leave entry (`pendingLeave|{uid}`), detaches listeners, and removes `uid` from `groups/{gid}.memberUids` and `organizerUids` (promoting remaining members if `uid` was the last organizer, or setting `closed: true` if `uid` was the sole member). Retries offline leaves automatically on subsequent sync updates.
- **Phone-number invites (Step 4b):**
  - *Claim:* after Google sign-in, the phone creates `phoneClaims/{phone10}` with its `uid` (first account wins; the number is self-declared, not SMS-verified). When the number changes, the old claim is released. If another account already holds the number, no invites arrive and Settings says so.
  - *Publish:* during a sync, a member's phone writes `invites/{phone10}/groups/{gid}` (`groupName`, `inviterName`, `joinCode6`, `currencyCode`, `createdAt`) for every other member that has a phone number and whose invite is still pending. Each invite is written once per phone; it is deleted again when that member is removed or leaves.
  - *Receive:* the claimant lists `invites/{phone10}/groups` (also through a live listener while the app is open), joins each trip in join-only mode with the code from the invite, syncs the ledger into Room (the member row stays `PENDING` until accepted in the app) and deletes the invite. Invites to a trip this phone already left are ignored.
- **Known limits:** Removing another member relies on the removed phone running an updated app to drop its own UID from `memberUids`. Solo trips are marked `closed: true` rather than deleted because `groups/{gid}` deletion is disallowed by security rules.

## Group subcollections (`groups/{gid}/...`)

- `members/{memberId}`
  - `j`: string (JSON-encoded `GroupMemberEntity`)
  - `name`: string
  - `deleted`: boolean (`false`)
  - `updatedAt`: server timestamp
- `expenses/{expenseId}`
  - Live expense:
    - `j`: string (`{"e": <ExpenseEntity JSON>, "s": [<ExpenseSplitEntity JSON>...]}`)
    - `title`: string
    - `payerId`: string
    - `totalAmountCents`: int (>= 0)
    - `version`: int (`rowVersion`, monotonically non-decreasing across updates)
    - `deleted`: boolean (`false`)
    - `splits`: list of `{ memberId, finalOwedCents }`
    - `updatedAt`: server timestamp
  - Tombstone (soft delete):
    - `deleted`: boolean (`true`)
    - `deletedAtMs`: int
    - `totalAmountCents`: int (`0`)
    - `version`: int (`Long.MAX_VALUE`)
    - `payerId`: string (`""`)
    - `splits`: list (`[]`)
    - `j`: string (`""`)
    - `updatedAt`: server timestamp
- `settlements/{settlementId}` (Trip Fund advances keep the `advance_` ID prefix)
  - Live settlement:
    - `j`: string (JSON-encoded `SettlementEntity`)
    - `amountCents`: int (> 0)
    - `deleted`: boolean (`false`)
    - `fromMemberId`: string
    - `toMemberId`: string
    - `updatedAt`: server timestamp
  - Tombstone (soft delete):
    - `deleted`: boolean (`true`)
    - `deletedAtMs`: int
    - `amountCents`: int (`1`, satisfying the positive `amountCents` rule)
    - `j`: string (`""`)
    - `updatedAt`: server timestamp
- `extras/{docId}`
  - `extras/meta`: `{ j: <JSON with group, joinCode6, organizerPhone10, deletedMemberIds, removedMemberPhones, organizerRolesByKey, optional customCategories & tripLifecycle, updatedAtEpochMs>, updatedAt }`
  - `extras/flight_<sanitizedPnr>` / `extras/train_<sanitizedPnr>`: `{ k: <pnr>, j: <snapshot JSON>, updatedAt }`
  - `extras/revisions`: `{ j: <JSON array of compact edit history>, updatedAt }` (uploaded alongside expense writes)
