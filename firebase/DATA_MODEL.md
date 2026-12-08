# SplitMate Firestore Data Model (Step 6)

All monetary amounts are stored as integer paise (`int` / `Long`). Every write stamps `updatedAt` (or `claimedAt`) with Firestore `serverTimestamp()`. Since Step 6 (rc34) Firestore is the only sync: the old `ntfy.sh` relay, the online-presence heartbeat and the phone + PIN sign-in are removed. A phone that is not signed in with Google keeps everything locally and uploads it after sign-in. Firestore supports full trip restore, join-by-code, join-code backfill, and leaving/removal.

## Top-level collections

- `users/{uid}`
  - `displayName`: string. rc33: the user's own name, saved after Google sign-in whenever it changes (the placeholder name "You" is never saved). A phone that has no name of its own takes it back from here after sign-in; a name typed on the phone is never replaced.
  - `phone10`: string (10-digit Indian phone number, self-declared). Written whenever the phone claims its number; a new phone that was set up without a number reads it back after Google sign-in so it can tell which trip member is the user.
  - `avatarSeed`: string. rc33: saved and taken back together with `displayName`.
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
  - `leftUids`: optional array of UIDs. A sole member cannot be removed from `memberUids` (the rules require an organizer), so leaving marks only that person as having left. Restore skips the trip for them; anyone who joins later still finds it. Joining again clears the mark.
  - `closed`: legacy boolean written by rc29/rc30 for the same case. It is still honoured, but only while the trip has a single member.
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
- **Restore on new phone / reinstall:** Queries `groups` where `memberUids array-contains uid`, skipping trips where the user is in `leftUids` (or a single-member trip with the legacy `closed == true`) and any group in the local pending-leave queue. The background sync runs this query at most every 15 minutes; sign-in, a manual sync and a new invite run it at once. Discovered trips not yet on the phone are attached in join-only mode (`tryJoin` only, never `tryCreate`) and synced into Room if not locally tombstoned as removed.
- **Join by code:** Looks up `joinCodes/{code6}` in Firestore (needs Google sign-in), joins the resolved `groups/{gid}` in join-only mode, and pulls the Firestore snapshot into the local merge.
- **Leave / organizer removal:** Persists a per-UID pending-leave entry (`pendingLeave|{uid}`), detaches listeners, and removes `uid` from `groups/{gid}.memberUids` and `organizerUids` with `arrayRemove` (promoting remaining members if `uid` was the last organizer, or adding `uid` to `leftUids` if `uid` was the sole member). Retries offline leaves automatically on subsequent sync updates.
- **Phone-number invites (Step 4b):**
  - *Claim:* after Google sign-in, the phone creates `phoneClaims/{phone10}` with its `uid` (first account wins; the number is self-declared, not SMS-verified). When the number changes, the old claim is released. If another account already holds the number, no invites arrive and Settings says so.
  - *Publish:* during a sync, a member's phone writes `invites/{phone10}/groups/{gid}` (`groupName`, `inviterName`, `joinCode6`, `currencyCode`, `createdAt`) for every other member that has a phone number and whose invite is still pending. Each invite is written once per phone; it is deleted again when that member is removed or leaves.
  - *Receive:* the claimant lists `invites/{phone10}/groups` (also through a live listener while the app is open), joins each trip in join-only mode with the code from the invite, syncs the ledger into Room (the member row stays `PENDING` until accepted in the app) and deletes the invite. Invites to a trip this phone already left are ignored.
- **Removed members (rc31):** when a sync uploads a removal, every member record still alive in Firestore whose id is tombstoned or whose phone number is in `removedMemberPhones` is rewritten with `deleted: true`. A person can exist under two member ids for one number; the second record used to stay alive and bring them back.
- **Known limits:** Removing another member relies on the removed phone running an updated app to drop its own UID from `memberUids`. A sole member who leaves stays in `memberUids` (marked in `leftUids`) because the rules require at least one organizer and forbid deleting `groups/{gid}`. The restore path never calls leave for a trip this phone remembers leaving; it only skips it.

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
- Cancelled tickets (rc36): a cancelled ticket stays the same `expenses/{expenseId}` record. `totalAmountCents` and `splits` hold what the group lost (fare minus refund), split equally, so older builds compute the right balances. The fare and shares from before the cancellation travel inside `j` as the expense field `cx` (compact JSON; absent on normal expenses). No rules change.
- `extras/{docId}`
  - `extras/meta`: `{ j: <JSON with group, joinCode6, organizerPhone10, deletedMemberIds, removedMemberPhones, organizerRolesByKey, optional customCategories & tripLifecycle, updatedAtEpochMs>, updatedAt }`
  - `extras/flight_<sanitizedPnr>` / `extras/train_<sanitizedPnr>`: `{ k: <pnr>, j: <snapshot JSON>, updatedAt }`
  - `extras/revisions`: `{ j: <JSON array of compact edit history>, updatedAt }` (uploaded alongside expense writes)
  - `extras/plan` (rc33): `{ j: <shared trip plan JSON, the same compact manifest the old plan topic carries, at most 3,000 bytes>, updatedAt }`. Holds only the latest plan; each phone merges what it reads into its own copy and uploads again when its copy has something the server copy lacks. The stay location is included only when the planner switched sharing on. The money sync ignores this record.
