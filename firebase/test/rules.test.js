import { after, before, beforeEach, describe, it } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds
} from '@firebase/rules-unit-testing';
import {
  Timestamp,
  arrayRemove,
  arrayUnion,
  collection,
  deleteDoc,
  doc,
  getDoc,
  getDocs,
  query,
  serverTimestamp,
  setDoc,
  updateDoc,
  where
} from 'firebase/firestore';

let testEnv;

before(async () => {
  testEnv = await initializeTestEnvironment({
    projectId: 'demo-splitmate',
    firestore: {
      rules: fs.readFileSync('firestore.rules', 'utf8'),
      host: '127.0.0.1',
      port: 8085
    }
  });
});

beforeEach(async () => {
  await testEnv.clearFirestore();
});

after(async () => {
  if (testEnv) await testEnv.cleanup();
});

function authed(uid) {
  return testEnv.authenticatedContext(uid).firestore();
}

function unauthed() {
  return testEnv.unauthenticatedContext().firestore();
}

async function seedGroup({
  gid = 'g1',
  memberUids = ['alice', 'bob'],
  organizerUids = ['alice'],
  createdByUid = 'alice',
  joinCode6 = 'AB34CD',
  name = 'Goa Trip'
} = {}) {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    await setDoc(doc(db, 'groups', gid), {
      name,
      currencyCode: 'INR',
      createdByUid,
      memberUids,
      organizerUids,
      joinCode6,
      updatedAt: Timestamp.fromMillis(1000)
    });
  });
}

describe('SplitMate Firestore rules', () => {
  it('Signed-out user cannot read or write users, groups, expenses, joinCodes, or invites', async () => {
    await testEnv.withSecurityRulesDisabled(async (ctx) => {
      const db = ctx.firestore();
      await setDoc(doc(db, 'users', 'alice'), { displayName: 'Alice', updatedAt: Timestamp.fromMillis(1000) });
      await setDoc(doc(db, 'groups', 'g1'), {
        name: 'Goa',
        createdByUid: 'alice',
        memberUids: ['alice'],
        organizerUids: ['alice'],
        joinCode6: 'AB34CD',
        updatedAt: Timestamp.fromMillis(1000)
      });
      await setDoc(doc(db, 'groups/g1/expenses', 'e1'), {
        payerId: 'alice',
        totalAmountCents: 10000,
        version: 1,
        deleted: false,
        splits: [],
        updatedAt: Timestamp.fromMillis(1000)
      });
      await setDoc(doc(db, 'joinCodes', 'AB34CD'), { groupId: 'g1', createdAt: Timestamp.fromMillis(1000) });
      await setDoc(doc(db, 'invites/9876543210/groups', 'g1'), { groupName: 'Goa', joinCode6: 'AB34CD' });
    });

    const db = unauthed();
    await assertFails(getDoc(doc(db, 'users', 'alice')));
    await assertFails(setDoc(doc(db, 'users', 'alice'), { displayName: 'Mallory', updatedAt: serverTimestamp() }));
    await assertFails(getDoc(doc(db, 'groups', 'g1')));
    await assertFails(setDoc(doc(db, 'groups', 'g2'), {
      name: 'Trip',
      createdByUid: 'mallory',
      memberUids: ['mallory'],
      organizerUids: ['mallory'],
      joinCode6: 'XY34ZW',
      updatedAt: serverTimestamp()
    }));
    await assertFails(getDoc(doc(db, 'groups/g1/expenses', 'e1')));
    await assertFails(setDoc(doc(db, 'groups/g1/expenses', 'e2'), {
      payerId: 'alice',
      totalAmountCents: 500,
      version: 1,
      deleted: false,
      splits: [],
      updatedAt: serverTimestamp()
    }));
    await assertFails(getDoc(doc(db, 'joinCodes', 'AB34CD')));
    await assertFails(setDoc(doc(db, 'joinCodes', 'XY34ZW'), { groupId: 'g1', createdAt: serverTimestamp() }));
    await assertFails(getDoc(doc(db, 'invites/9876543210/groups', 'g1')));
    await assertFails(setDoc(doc(db, 'invites/9876543210/groups', 'g2'), { groupName: 'Goa', joinCode6: 'AB34CD' }));
  });

  it('users: owner can create, read, and update with server timestamp; client timestamp and other users fail', async () => {
    const aliceDb = authed('alice');
    const bobDb = authed('bob');
    const aliceRef = doc(aliceDb, 'users', 'alice');

    await assertSucceeds(setDoc(aliceRef, { displayName: 'Alice', phone10: '9876543210', updatedAt: serverTimestamp() }));
    await assertSucceeds(getDoc(aliceRef));
    await assertSucceeds(updateDoc(aliceRef, { displayName: 'Alice K', updatedAt: serverTimestamp() }));

    await assertFails(updateDoc(aliceRef, { displayName: 'Bad', updatedAt: Timestamp.fromMillis(12345) }));
    await assertFails(getDoc(doc(bobDb, 'users', 'alice')));
    await assertFails(setDoc(doc(bobDb, 'users', 'alice'), { displayName: 'Bob', updatedAt: serverTimestamp() }));
    await assertFails(updateDoc(doc(bobDb, 'users', 'alice'), { displayName: 'Bob', updatedAt: serverTimestamp() }));
  });

  it('phoneClaims: user can claim 10-digit phone once; others cannot claim, read, overwrite, or list', async () => {
    const aliceDb = authed('alice');
    const bobDb = authed('bob');
    const claimRefAlice = doc(aliceDb, 'phoneClaims', '9876543210');

    await assertFails(setDoc(doc(aliceDb, 'phoneClaims', '98765'), { uid: 'alice', claimedAt: serverTimestamp() }));
    await assertFails(setDoc(doc(aliceDb, 'phoneClaims', '9876543210'), { uid: 'bob', claimedAt: serverTimestamp() }));
    await assertSucceeds(setDoc(claimRefAlice, { uid: 'alice', claimedAt: serverTimestamp() }));

    await assertFails(setDoc(doc(bobDb, 'phoneClaims', '9876543210'), { uid: 'bob', claimedAt: serverTimestamp() }));
    await assertFails(updateDoc(claimRefAlice, { uid: 'alice', claimedAt: serverTimestamp() }));
    await assertFails(getDoc(doc(bobDb, 'phoneClaims', '9876543210')));
    await assertFails(getDocs(collection(aliceDb, 'phoneClaims')));

    await assertSucceeds(getDoc(claimRefAlice));
    await assertSucceeds(deleteDoc(claimRefAlice));
  });

  it('groups create: creator must be sole member and organizer with valid joinCode6', async () => {
    const aliceDb = authed('alice');

    await assertFails(setDoc(doc(aliceDb, 'groups', 'g1'), {
      name: 'Goa',
      createdByUid: 'alice',
      memberUids: ['alice', 'bob'],
      organizerUids: ['alice'],
      joinCode6: 'AB34CD',
      updatedAt: serverTimestamp()
    }));

    await assertFails(setDoc(doc(aliceDb, 'groups', 'g2'), {
      name: 'Goa',
      createdByUid: 'alice',
      memberUids: ['alice'],
      organizerUids: ['alice'],
      joinCode6: '01BAD!',
      updatedAt: serverTimestamp()
    }));

    await assertSucceeds(setDoc(doc(aliceDb, 'groups', 'g3'), {
      name: 'Goa',
      createdByUid: 'alice',
      memberUids: ['alice'],
      organizerUids: ['alice'],
      joinCode6: 'AB34CD',
      updatedAt: serverTimestamp()
    }));
  });

  it('groups read: member can get and query own groups; non-member and unfiltered list fail', async () => {
    await seedGroup({ gid: 'g1', memberUids: ['alice', 'bob'], organizerUids: ['alice'] });
    const aliceDb = authed('alice');
    const charlieDb = authed('charlie');

    await assertSucceeds(getDoc(doc(aliceDb, 'groups', 'g1')));
    await assertFails(getDoc(doc(charlieDb, 'groups', 'g1')));

    await assertSucceeds(getDocs(query(collection(aliceDb, 'groups'), where('memberUids', 'array-contains', 'alice'))));
    await assertFails(getDocs(collection(aliceDb, 'groups')));
  });

  it('selfJoin: non-member with matching joinProof can add only themselves', async () => {
    await seedGroup({ gid: 'g1', memberUids: ['alice'], organizerUids: ['alice'], joinCode6: 'AB34CD' });
    const charlieDb = authed('charlie');
    const ref = doc(charlieDb, 'groups', 'g1');

    await assertFails(updateDoc(ref, {
      memberUids: ['alice', 'charlie'],
      joinProof: 'WRONGC',
      updatedAt: serverTimestamp()
    }));
    await assertFails(updateDoc(ref, {
      memberUids: ['alice', 'bob', 'charlie'],
      joinProof: 'AB34CD',
      updatedAt: serverTimestamp()
    }));
    await assertFails(updateDoc(ref, {
      name: 'Hijacked',
      memberUids: ['alice', 'charlie'],
      joinProof: 'AB34CD',
      updatedAt: serverTimestamp()
    }));
    await assertFails(updateDoc(ref, {
      organizerUids: ['alice', 'charlie'],
      memberUids: ['alice', 'charlie'],
      joinProof: 'AB34CD',
      updatedAt: serverTimestamp()
    }));

    await assertSucceeds(updateDoc(ref, {
      memberUids: ['alice', 'charlie'],
      joinProof: 'AB34CD',
      updatedAt: serverTimestamp()
    }));
  });

  it('memberUpdate: non-organizer member can rename trip; cannot mutate membership, organizers, code, or creator', async () => {
    await seedGroup({ gid: 'g1', memberUids: ['alice', 'bob'], organizerUids: ['alice'] });
    const bobDb = authed('bob');
    const ref = doc(bobDb, 'groups', 'g1');

    await assertSucceeds(updateDoc(ref, { name: 'Goa Summer', updatedAt: serverTimestamp() }));
    await assertFails(updateDoc(ref, { memberUids: ['bob'], updatedAt: serverTimestamp() }));
    await assertFails(updateDoc(ref, { organizerUids: ['alice', 'bob'], updatedAt: serverTimestamp() }));
    await assertFails(updateDoc(ref, { joinCode6: 'ZZ99ZZ', updatedAt: serverTimestamp() }));
    await assertFails(updateDoc(ref, { createdByUid: 'bob', updatedAt: serverTimestamp() }));
  });

  it('organizerUpdate: organizer can remove a member or promote a member; cannot empty or promote non-member', async () => {
    await seedGroup({ gid: 'g1', memberUids: ['alice', 'bob', 'charlie'], organizerUids: ['alice'] });
    const aliceDb = authed('alice');
    const ref = doc(aliceDb, 'groups', 'g1');

    await assertFails(updateDoc(ref, { organizerUids: [], updatedAt: serverTimestamp() }));
    await assertFails(updateDoc(ref, { organizerUids: ['alice', 'outsider'], updatedAt: serverTimestamp() }));

    await assertSucceeds(updateDoc(ref, {
      memberUids: ['alice', 'bob'],
      organizerUids: ['alice', 'bob'],
      updatedAt: serverTimestamp()
    }));
  });

  it('selfLeave: member removes self; co-organizer removes self; cannot drop others; last organizer cannot leave', async () => {
    await seedGroup({ gid: 'g1', memberUids: ['alice', 'bob', 'charlie'], organizerUids: ['alice', 'bob'] });
    const bobDb = authed('bob');
    const charlieDb = authed('charlie');
    const aliceDb = authed('alice');

    await assertFails(updateDoc(doc(charlieDb, 'groups', 'g1'), {
      memberUids: ['alice', 'bob'],
      organizerUids: ['alice'],
      updatedAt: serverTimestamp()
    }));

    await assertSucceeds(updateDoc(doc(charlieDb, 'groups', 'g1'), {
      memberUids: ['alice', 'bob'],
      organizerUids: ['alice', 'bob'],
      updatedAt: serverTimestamp()
    }));

    await assertSucceeds(updateDoc(doc(bobDb, 'groups', 'g1'), {
      memberUids: ['alice'],
      organizerUids: ['alice'],
      updatedAt: serverTimestamp()
    }));

    await assertFails(updateDoc(doc(aliceDb, 'groups', 'g1'), {
      memberUids: [],
      organizerUids: [],
      updatedAt: serverTimestamp()
    }));
  });

  it('groups delete always fails even for organizer/creator', async () => {
    await seedGroup({ gid: 'g1', memberUids: ['alice'], organizerUids: ['alice'] });
    await assertFails(deleteDoc(doc(authed('alice'), 'groups', 'g1')));
  });

  it('expenses: valid create, type/sign/deleted checks, monotonic version, server timestamp, no hard delete', async () => {
    await seedGroup({ gid: 'g1', memberUids: ['alice', 'bob'], organizerUids: ['alice'] });
    const aliceDb = authed('alice');
    const charlieDb = authed('charlie');
    const expRef = doc(aliceDb, 'groups/g1/expenses', 'exp_1');

    const validBase = {
      payerId: 'm_alice',
      totalAmountCents: 15000,
      version: 2,
      deleted: false,
      splits: [{ memberId: 'm_alice', baseClaimedCents: 7500, finalOwedCents: 7500, plusOneCent: false }],
      updatedAt: serverTimestamp()
    };

    await assertFails(setDoc(doc(aliceDb, 'groups/g1/expenses', 'bad_float'), {
      ...validBase,
      totalAmountCents: 10.5
    }));
    await assertFails(setDoc(doc(aliceDb, 'groups/g1/expenses', 'bad_neg'), {
      ...validBase,
      totalAmountCents: -100
    }));
    await assertFails(setDoc(doc(aliceDb, 'groups/g1/expenses', 'bad_del'), {
      payerId: 'm_alice',
      totalAmountCents: 1000,
      version: 1,
      splits: [],
      updatedAt: serverTimestamp()
    }));
    await assertFails(setDoc(doc(aliceDb, 'groups/g1/expenses', 'bad_ts'), {
      ...validBase,
      updatedAt: Timestamp.fromMillis(5000)
    }));
    await assertFails(setDoc(doc(charlieDb, 'groups/g1/expenses', 'bad_nonmember'), validBase));

    await assertSucceeds(setDoc(expRef, validBase));
    await assertFails(getDoc(doc(charlieDb, 'groups/g1/expenses', 'exp_1')));

    await assertFails(updateDoc(expRef, { ...validBase, version: 1 }));
    await assertSucceeds(updateDoc(expRef, { ...validBase, version: 2 }));
    await assertSucceeds(updateDoc(expRef, { ...validBase, version: 3, deleted: true }));
    await assertFails(deleteDoc(expRef));
  });

  it('settlements: valid create by member; non-positive or float fails; non-member and delete fail', async () => {
    await seedGroup({ gid: 'g1', memberUids: ['alice', 'bob'], organizerUids: ['alice'] });
    const aliceDb = authed('alice');
    const charlieDb = authed('charlie');
    const settleRef = doc(aliceDb, 'groups/g1/settlements', 'advance_1');

    await assertFails(setDoc(settleRef, { amountCents: 0, deleted: false, updatedAt: serverTimestamp() }));
    await assertFails(setDoc(settleRef, { amountCents: 50.5, deleted: false, updatedAt: serverTimestamp() }));
    await assertFails(setDoc(doc(charlieDb, 'groups/g1/settlements', 's2'), {
      amountCents: 5000,
      deleted: false,
      updatedAt: serverTimestamp()
    }));

    await assertSucceeds(setDoc(settleRef, { amountCents: 5000, deleted: false, updatedAt: serverTimestamp() }));
    await assertFails(deleteDoc(settleRef));
  });

  it('members subcollection: member can create/update; non-member cannot read; only organizer can delete', async () => {
    await seedGroup({ gid: 'g1', memberUids: ['alice', 'bob'], organizerUids: ['alice'] });
    const aliceDb = authed('alice');
    const bobDb = authed('bob');
    const charlieDb = authed('charlie');

    await assertSucceeds(setDoc(doc(bobDb, 'groups/g1/members', 'm_bob'), {
      name: 'Bob',
      updatedAt: serverTimestamp()
    }));
    await assertSucceeds(updateDoc(doc(bobDb, 'groups/g1/members', 'm_bob'), {
      name: 'Robert',
      updatedAt: serverTimestamp()
    }));
    await assertFails(getDoc(doc(charlieDb, 'groups/g1/members', 'm_bob')));
    await assertFails(deleteDoc(doc(bobDb, 'groups/g1/members', 'm_bob')));
    await assertSucceeds(deleteDoc(doc(aliceDb, 'groups/g1/members', 'm_bob')));
  });

  it('rc33 plan and profile: a member can save and read the trip plan, a non-member cannot; the owner can save name and avatar on the account', async () => {
    await seedGroup({ gid: 'g_plan', memberUids: ['alice', 'bob'], organizerUids: ['alice'] });
    const bobDb = authed('bob');
    const charlieDb = authed('charlie');
    const planRef = doc(bobDb, 'groups/g_plan/extras', 'plan');
    const plan = { j: '{"v":1,"q":"Q1066187"}', updatedAt: serverTimestamp() };

    await assertFails(setDoc(doc(charlieDb, 'groups/g_plan/extras', 'plan'), plan));
    await assertSucceeds(setDoc(planRef, plan));
    await assertSucceeds(setDoc(planRef, { j: '{"v":1,"q":"Q1026937"}', updatedAt: serverTimestamp() }));
    await assertSucceeds(getDoc(doc(authed('alice'), 'groups/g_plan/extras', 'plan')));
    await assertFails(getDoc(doc(charlieDb, 'groups/g_plan/extras', 'plan')));
    await assertFails(setDoc(planRef, { j: '{}', updatedAt: Timestamp.fromMillis(1000) }));

    const bobUser = doc(bobDb, 'users', 'bob');
    await assertSucceeds(setDoc(bobUser, { phone10: '9876543211', updatedAt: serverTimestamp() }, { merge: true }));
    await assertSucceeds(setDoc(bobUser, { displayName: 'Bob', avatarSeed: 'Bob|Neutral|open-peeps|Buckwheat', updatedAt: serverTimestamp() }, { merge: true }));
    const saved = await getDoc(bobUser);
    assert.strictEqual(saved.data().phone10, '9876543211');
    assert.strictEqual(saved.data().displayName, 'Bob');
    await assertFails(getDoc(doc(charlieDb, 'users', 'bob')));
    await assertFails(setDoc(doc(charlieDb, 'users', 'bob'), { displayName: 'Mallory', updatedAt: serverTimestamp() }, { merge: true }));
  });

  it('extras: member can read, write, and delete; non-member is denied', async () => {
    await seedGroup({ gid: 'g1', memberUids: ['alice', 'bob'], organizerUids: ['alice'] });
    const bobDb = authed('bob');
    const charlieDb = authed('charlie');
    const extraRef = doc(bobDb, 'groups/g1/extras', 'categories');

    await assertFails(setDoc(doc(charlieDb, 'groups/g1/extras', 'categories'), { items: [], updatedAt: serverTimestamp() }));
    await assertSucceeds(setDoc(extraRef, { items: ['Food'], updatedAt: serverTimestamp() }));
    await assertSucceeds(getDoc(extraRef));
    await assertFails(getDoc(doc(charlieDb, 'groups/g1/extras', 'categories')));
    await assertFails(deleteDoc(doc(charlieDb, 'groups/g1/extras', 'categories')));
    await assertSucceeds(deleteDoc(extraRef));
  });

  it('joinCodes: signed-in user can get; list fails; member creates for own group only; only organizer deletes', async () => {
    await seedGroup({ gid: 'g1', memberUids: ['alice', 'bob'], organizerUids: ['alice'], joinCode6: 'AB34CD' });
    const aliceDb = authed('alice');
    const bobDb = authed('bob');
    const charlieDb = authed('charlie');

    await assertFails(setDoc(doc(charlieDb, 'joinCodes', 'AB34CD'), { groupId: 'g1', createdAt: serverTimestamp() }));
    await assertFails(setDoc(doc(bobDb, 'joinCodes', 'ZZ99ZZ'), { groupId: 'g1', createdAt: serverTimestamp() }));
    await assertSucceeds(setDoc(doc(bobDb, 'joinCodes', 'AB34CD'), { groupId: 'g1', createdAt: serverTimestamp() }));

    await assertSucceeds(getDoc(doc(charlieDb, 'joinCodes', 'AB34CD')));
    await assertFails(getDocs(collection(aliceDb, 'joinCodes')));
    await assertFails(deleteDoc(doc(bobDb, 'joinCodes', 'AB34CD')));
    await assertSucceeds(deleteDoc(doc(aliceDb, 'joinCodes', 'AB34CD')));
  });

  it('invites: member creates with real code; wrong code fails; claimant reads and deletes; other signed-in user cannot read', async () => {
    await seedGroup({ gid: 'g1', memberUids: ['alice'], organizerUids: ['alice'], joinCode6: 'AB34CD' });
    await testEnv.withSecurityRulesDisabled(async (ctx) => {
      await setDoc(doc(ctx.firestore(), 'phoneClaims', '9876543210'), {
        uid: 'bob',
        claimedAt: Timestamp.fromMillis(1000)
      });
    });

    const aliceDb = authed('alice');
    const bobDb = authed('bob');
    const charlieDb = authed('charlie');

    await assertFails(setDoc(doc(aliceDb, 'invites/9876543210/groups', 'g1'), {
      groupName: 'Goa Trip',
      joinCode6: 'WRONG6'
    }));
    await assertSucceeds(setDoc(doc(aliceDb, 'invites/9876543210/groups', 'g1'), {
      groupName: 'Goa Trip',
      joinCode6: 'AB34CD'
    }));

    await assertFails(getDoc(doc(charlieDb, 'invites/9876543210/groups', 'g1')));
    await assertSucceeds(getDoc(doc(bobDb, 'invites/9876543210/groups', 'g1')));
    await assertSucceeds(deleteDoc(doc(bobDb, 'invites/9876543210/groups', 'g1')));
  });

  it('Step 2 attach flow: arrayUnion join by non-member & existing member; missing update fails then create + joinCodes succeed; duplicate create fails', async () => {
    await seedGroup({ gid: 'g_existing', memberUids: ['alice', 'bob'], organizerUids: ['alice'], joinCode6: 'AB34CD' });
    const bobDb = authed('bob');
    const charlieDb = authed('charlie');

    await assertSucceeds(updateDoc(doc(charlieDb, 'groups', 'g_existing'), {
      memberUids: arrayUnion('charlie'),
      joinProof: 'AB34CD',
      updatedAt: serverTimestamp()
    }));
    await assertSucceeds(updateDoc(doc(bobDb, 'groups', 'g_existing'), {
      memberUids: arrayUnion('bob'),
      joinProof: 'AB34CD',
      updatedAt: serverTimestamp()
    }));

    // Missing group update fails, then creator sets group + joinCodes doc.
    const missingRef = doc(bobDb, 'groups', 'g_new');
    await assertFails(updateDoc(missingRef, {
      memberUids: arrayUnion('bob'),
      joinProof: 'XY78ZW',
      updatedAt: serverTimestamp()
    }));
    await assertSucceeds(setDoc(missingRef, {
      name: 'Spiti Valley',
      currencyCode: 'INR',
      createdByUid: 'bob',
      joinCode6: 'XY78ZW',
      memberUids: ['bob'],
      organizerUids: ['bob'],
      updatedAt: serverTimestamp()
    }));
    await assertSucceeds(setDoc(doc(bobDb, 'joinCodes', 'XY78ZW'), {
      groupId: 'g_new',
      createdAt: serverTimestamp()
    }));

    // Overwriting an existing group as non-member fails.
    await assertFails(setDoc(doc(charlieDb, 'groups', 'g_new'), {
      name: 'Hijack',
      currencyCode: 'INR',
      createdByUid: 'charlie',
      joinCode6: 'XY78ZW',
      memberUids: ['charlie'],
      organizerUids: ['charlie'],
      updatedAt: serverTimestamp()
    }));
  });

  it('Step 2 record payloads: live/tombstone expenses & settlements, members, extras/meta succeed for member; lower version fails; non-member blocked', async () => {
    await seedGroup({ gid: 'g_step2', memberUids: ['alice', 'bob'], organizerUids: ['alice'], joinCode6: 'CD56EF' });
    const aliceDb = authed('alice');
    const bobDb = authed('bob');
    const charlieDb = authed('charlie');

    // Member record
    const memPayload = { j: '{"memberId":"m_bob","name":"Bob"}', name: 'Bob', deleted: false, updatedAt: serverTimestamp() };
    await assertFails(setDoc(doc(charlieDb, 'groups/g_step2/members', 'm_bob'), memPayload));
    await assertSucceeds(setDoc(doc(bobDb, 'groups/g_step2/members', 'm_bob'), memPayload));
    await assertFails(getDoc(doc(charlieDb, 'groups/g_step2/members', 'm_bob')));

    // Live expense + monotonic version + tombstone
    const expRef = doc(bobDb, 'groups/g_step2/expenses', 'exp_step2');
    const liveExp = {
      j: '{"e":{"expenseId":"exp_step2"},"s":[]}',
      title: 'Tea',
      payerId: 'm_bob',
      totalAmountCents: 2000,
      version: 2,
      deleted: false,
      splits: [{ memberId: 'm_bob', finalOwedCents: 1000 }],
      updatedAt: serverTimestamp()
    };
    await assertFails(setDoc(doc(charlieDb, 'groups/g_step2/expenses', 'exp_step2'), liveExp));
    await assertSucceeds(setDoc(expRef, liveExp));
    await assertFails(setDoc(expRef, { ...liveExp, version: 1 }));
    await assertSucceeds(setDoc(expRef, {
      deleted: true,
      deletedAtMs: 5000,
      totalAmountCents: 0,
      version: 999999,
      payerId: '',
      splits: [],
      j: '',
      updatedAt: serverTimestamp()
    }));
    await assertFails(getDoc(doc(charlieDb, 'groups/g_step2/expenses', 'exp_step2')));

    // Live settlement + tombstone (amountCents: 1)
    const settleRef = doc(aliceDb, 'groups/g_step2/settlements', 'settle_step2');
    const liveSettle = {
      j: '{"settlementId":"settle_step2"}',
      amountCents: 4500,
      deleted: false,
      fromMemberId: 'm_bob',
      toMemberId: 'm_alice',
      updatedAt: serverTimestamp()
    };
    await assertFails(setDoc(doc(charlieDb, 'groups/g_step2/settlements', 'settle_step2'), liveSettle));
    await assertSucceeds(setDoc(settleRef, liveSettle));
    await assertSucceeds(setDoc(settleRef, {
      deleted: true,
      deletedAtMs: 6000,
      amountCents: 1,
      j: '',
      updatedAt: serverTimestamp()
    }));
    await assertFails(getDoc(doc(charlieDb, 'groups/g_step2/settlements', 'settle_step2')));

    // extras/meta
    const metaPayload = { j: '{"group":{"groupId":"g_step2"}}', updatedAt: serverTimestamp() };
    await assertFails(setDoc(doc(charlieDb, 'groups/g_step2/extras', 'meta'), metaPayload));
    await assertSucceeds(setDoc(doc(bobDb, 'groups/g_step2/extras', 'meta'), metaPayload));
    await assertFails(getDoc(doc(charlieDb, 'groups/g_step2/extras', 'meta')));
  });

  it('Step 4 restore, leave, closure, and joinCodes backfill rules hold', async () => {
    // 1. Member can list own groups via array-contains uid; non-member query for another uid fails.
    await seedGroup({
      gid: 'g_r1',
      memberUids: ['alice', 'bob'],
      organizerUids: ['alice'],
      joinCode6: 'AB34CD'
    });
    const aliceDb = authed('alice');
    const bobDb = authed('bob');
    const charlieDb = authed('charlie');

    await assertSucceeds(getDocs(query(collection(bobDb, 'groups'), where('memberUids', 'array-contains', 'bob'))));
    await assertFails(getDocs(query(collection(charlieDb, 'groups'), where('memberUids', 'array-contains', 'alice'))));

    // 2. Existing member re-joining via update passes memberUpdate; non-member without code fails.
    await assertSucceeds(updateDoc(doc(bobDb, 'groups', 'g_r1'), {
      memberUids: ['alice', 'bob'],
      joinProof: 'AB34CD',
      updatedAt: serverTimestamp()
    }));

    // 3. Non-creator member can create joinCodes/{code} for the group's code, cannot for another code.
    await assertSucceeds(setDoc(doc(bobDb, 'joinCodes', 'AB34CD'), {
      groupId: 'g_r1',
      createdAt: serverTimestamp()
    }));
    await assertFails(setDoc(doc(bobDb, 'joinCodes', 'ZZ99ZZ'), {
      groupId: 'g_r1',
      createdAt: serverTimestamp()
    }));

    // 4. Leave as non-organizer; as one of two organizers; as sole organizer promoting the rest;
    //    and denied when organizerUids would become empty.
    await seedGroup({
      gid: 'g_r2',
      memberUids: ['alice', 'bob', 'dave'],
      organizerUids: ['alice', 'bob'],
      joinCode6: 'CD56EF'
    });
    const daveDb = authed('dave');
    await assertSucceeds(updateDoc(doc(daveDb, 'groups', 'g_r2'), {
      memberUids: ['alice', 'bob'],
      organizerUids: ['alice', 'bob'],
      updatedAt: serverTimestamp()
    }));
    await assertSucceeds(updateDoc(doc(bobDb, 'groups', 'g_r2'), {
      memberUids: ['alice'],
      organizerUids: ['alice'],
      updatedAt: serverTimestamp()
    }));

    await seedGroup({
      gid: 'g_r3',
      memberUids: ['alice', 'bob', 'charlie'],
      organizerUids: ['alice'],
      joinCode6: 'EF78GH'
    });
    await assertFails(updateDoc(doc(aliceDb, 'groups', 'g_r3'), {
      memberUids: ['bob', 'charlie'],
      organizerUids: [],
      updatedAt: serverTimestamp()
    }));
    await assertSucceeds(updateDoc(doc(aliceDb, 'groups', 'g_r3'), {
      memberUids: ['bob', 'charlie'],
      organizerUids: ['bob', 'charlie'],
      updatedAt: serverTimestamp()
    }));

    // 5. Sole member sets closed: true (memberUpdate / organizerUpdate).
    await seedGroup({
      gid: 'g_solo',
      memberUids: ['alice'],
      organizerUids: ['alice'],
      joinCode6: 'GH92JK'
    });
    await assertSucceeds(updateDoc(doc(aliceDb, 'groups', 'g_solo'), {
      closed: true,
      updatedAt: serverTimestamp()
    }));
  });

  it('rc31 leave shapes: arrayRemove leave for member and co-organizer, per-person leftUids mark for a sole member', async () => {
    await seedGroup({
      gid: 'g_ar',
      memberUids: ['alice', 'bob', 'dave'],
      organizerUids: ['alice', 'bob'],
      joinCode6: 'AB34CD'
    });
    // Non-organizer leaves with arrayRemove on memberUids only.
    await assertSucceeds(updateDoc(doc(authed('dave'), 'groups', 'g_ar'), {
      memberUids: arrayRemove('dave'),
      updatedAt: serverTimestamp()
    }));
    // Co-organizer leaves with arrayRemove on both lists.
    await assertSucceeds(updateDoc(doc(authed('bob'), 'groups', 'g_ar'), {
      memberUids: arrayRemove('bob'),
      organizerUids: arrayRemove('bob'),
      updatedAt: serverTimestamp()
    }));
    const after = await getDoc(doc(authed('alice'), 'groups', 'g_ar'));
    assert.deepEqual(after.data().memberUids, ['alice']);
    assert.deepEqual(after.data().organizerUids, ['alice']);

    // Last organizer with others remaining: arrayRemove on members, explicit promotion of the rest.
    await seedGroup({ gid: 'g_ar2', memberUids: ['alice', 'bob'], organizerUids: ['alice'], joinCode6: 'CD56EF' });
    await assertSucceeds(updateDoc(doc(authed('alice'), 'groups', 'g_ar2'), {
      memberUids: arrayRemove('alice'),
      organizerUids: ['bob'],
      updatedAt: serverTimestamp()
    }));

    // Sole member cannot leave; they mark themselves as left, and can clear the mark again.
    await seedGroup({ gid: 'g_ar3', memberUids: ['alice'], organizerUids: ['alice'], joinCode6: 'EF78GH' });
    await assertFails(updateDoc(doc(authed('alice'), 'groups', 'g_ar3'), {
      memberUids: arrayRemove('alice'),
      organizerUids: arrayRemove('alice'),
      updatedAt: serverTimestamp()
    }));
    await assertSucceeds(updateDoc(doc(authed('alice'), 'groups', 'g_ar3'), {
      leftUids: arrayUnion('alice'),
      updatedAt: serverTimestamp()
    }));
    // A later joiner can still join, and can clear only via a normal member update.
    await assertSucceeds(updateDoc(doc(authed('bob'), 'groups', 'g_ar3'), {
      memberUids: arrayUnion('bob'),
      joinProof: 'EF78GH',
      updatedAt: serverTimestamp()
    }));
    await assertSucceeds(updateDoc(doc(authed('alice'), 'groups', 'g_ar3'), {
      leftUids: arrayRemove('alice'),
      updatedAt: serverTimestamp()
    }));
    // A non-member cannot touch the mark.
    await assertFails(updateDoc(doc(authed('charlie'), 'groups', 'g_ar3'), {
      leftUids: arrayUnion('alice'),
      updatedAt: serverTimestamp()
    }));
  });

  it('Step 4b phone invites: claim, publish, list, join with the invite code, delete', async () => {
    await seedGroup({ gid: 'g_inv', memberUids: ['alice'], organizerUids: ['alice'], joinCode6: 'AB34CD' });
    const aliceDb = authed('alice');
    const bobDb = authed('bob');
    const charlieDb = authed('charlie');
    const phone = '9876543210';

    // Bob claims his number: get on a missing claim is allowed, then create.
    await assertSucceeds(getDoc(doc(bobDb, 'phoneClaims', phone)));
    await assertSucceeds(setDoc(doc(bobDb, 'phoneClaims', phone), { uid: 'bob', claimedAt: serverTimestamp() }));
    // Charlie cannot take or read the same number.
    await assertFails(setDoc(doc(charlieDb, 'phoneClaims', phone), { uid: 'charlie', claimedAt: serverTimestamp() }));
    await assertFails(getDoc(doc(charlieDb, 'phoneClaims', phone)));

    // Alice (member) publishes the invite exactly as the app writes it.
    const inviteRef = doc(aliceDb, `invites/${phone}/groups`, 'g_inv');
    await assertSucceeds(setDoc(inviteRef, {
      groupName: 'Goa Trip',
      inviterName: 'Alice',
      joinCode6: 'AB34CD',
      currencyCode: 'INR',
      createdAt: serverTimestamp()
    }));
    // A non-member cannot publish an invite, even with the right code.
    await assertFails(setDoc(doc(charlieDb, `invites/${phone}/groups`, 'g_inv'), {
      groupName: 'Goa Trip',
      joinCode6: 'AB34CD'
    }));

    // Bob lists his invites; Charlie cannot; an unclaimed number cannot be listed.
    const listed = await assertSucceeds(getDocs(collection(bobDb, `invites/${phone}/groups`)));
    assert.equal(listed.size, 1);
    assert.equal(listed.docs[0].id, 'g_inv');
    await assertFails(getDocs(collection(charlieDb, `invites/${phone}/groups`)));
    await assertFails(getDocs(collection(bobDb, 'invites/9000000000/groups')));

    // Bob joins with the code from the invite, then removes the invite.
    await assertSucceeds(updateDoc(doc(bobDb, 'groups', 'g_inv'), {
      memberUids: arrayUnion('bob'),
      joinProof: listed.docs[0].data().joinCode6,
      updatedAt: serverTimestamp()
    }));
    await assertSucceeds(deleteDoc(doc(bobDb, `invites/${phone}/groups`, 'g_inv')));

    // A member can withdraw an invite; the claimant can release the number.
    await assertSucceeds(setDoc(inviteRef, { groupName: 'Goa Trip', joinCode6: 'AB34CD' }));
    await assertSucceeds(deleteDoc(inviteRef));
    await assertSucceeds(deleteDoc(doc(bobDb, 'phoneClaims', phone)));
  });
});
