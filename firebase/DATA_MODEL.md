# SplitMate Firestore Data Model (Step 2)

All monetary amounts are stored as integer paise (`int` / `Long`). Every write stamps `updatedAt` (or `claimedAt`) with Firestore `serverTimestamp()`. In Step 2, Firestore runs in parallel with the existing `ntfy.sh` relay (dual transport).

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
  - `updatedAt`: server timestamp
- `invites/{phone10}/groups/{gid}`
  - `groupName`: string
  - `inviterName`: string
  - `joinCode6`: string (must match `groups/{gid}.joinCode6`)
  - `createdAt`: server timestamp

## Attach flow (Step 2)

When signed in, each non-demo local group automatically attaches to `groups/{gid}`:
1. Attempt self-join (`update` with `memberUids: arrayUnion(uid)`, `joinProof: joinCode6`, `updatedAt: serverTimestamp()`).
2. If the group doc does not exist yet, create `groups/{gid}` with the signed-in user as sole member and organizer (and best-effort create `joinCodes/{joinCode6}`).
3. Attach four real-time snapshot listeners (`members`, `expenses`, `settlements`, `extras`) with `MetadataChanges.INCLUDE`. Records are read/written only when all four listeners hold server-confirmed (`!isFromCache`) snapshots.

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
