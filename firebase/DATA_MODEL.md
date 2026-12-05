# SplitMate Firestore Data Model (Step 1)

All monetary amounts are stored as integer paise (`int` / `Long`). Every write stamps `updatedAt` (or `claimedAt`) with Firestore `serverTimestamp()`.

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
  - lifecycle fields (trip status, dates, end state)
  - `updatedAt`: server timestamp
- `invites/{phone10}/groups/{gid}`
  - `groupName`: string
  - `inviterName`: string
  - `joinCode6`: string (must match `groups/{gid}.joinCode6`)
  - `createdAt`: server timestamp

## Group subcollections (`groups/{gid}/...`)

- `members/{memberId}`
  - `name`: string
  - `avatarSeed`: string
  - `phone10`: string
  - `upiId`: string
  - `inviteStatus`: string (`"JOINED"`, `"PENDING"`, `"DECLINED"`)
  - `uid`: string? (nullable until the invited member signs in and claims the slot)
  - `inactiveSince`: timestamp? (set when a member with history becomes inactive)
  - `updatedAt`: server timestamp
- `expenses/{expenseId}`
  - All `ExpenseEntity` fields (`title`, `payerId`, `baseSubtotalCents`, `taxCents`, `tipCents`, `totalAmountCents`, `lockedMultiplier`, `unassignedBaseCents`, `currencyCode`, `lockedExchangeRate`, `expenseCategory`, `travelPnr`, `providerName`, `scheduledAtEpochMs`, `createdAt`, etc.)
  - `splits`: list of `{ memberId, baseClaimedCents, finalOwedCents, plusOneCent }`
  - `version`: integer (monotonically non-decreasing across updates)
  - `editedByUid`: string
  - `deleted`: boolean (soft delete only; expenses are never hard-deleted)
  - `updatedAt`: server timestamp
- `settlements/{settlementId}`
  - All `SettlementEntity` fields (`fromMemberId`, `fromMemberName`, `toMemberId`, `toMemberName`, `amountCents` > 0, `currencyCode`, `lockedExchangeRate`, `settledAt`); Trip Fund advances keep the `advance_` ID prefix
  - `deleted`: boolean (soft delete only; settlements are never hard-deleted)
  - `updatedAt`: server timestamp
- `extras/{docId}`
  - Custom expense categories, trip lifecycle metadata, and group-scoped ticket snapshots
  - `updatedAt`: server timestamp
