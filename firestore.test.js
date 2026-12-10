const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_123";
const ALICE_EMAIL = "alice@gmail.com";
const BOB_UID = "bob_456";
const BOB_EMAIL = "bob@gmail.com";
const CHARLIE_UID = "charlie_789";
const CHARLIE_EMAIL = "charlie@gmail.com";
const EVE_UID = "eve_999";
const EVE_EMAIL = "eve@gmail.com";

const GROUP_ID = "grp_rt05_001";
const PUBLIC_KAS_ID = "KAS-8A49B2X7";
const ALICE_SECRET = "A7kP9mQ2xR4vN8wL5zT3cF6h"; // 24 chars
const WRONG_SECRET = "Z9xC8vB7nM6aS5dF4gH3jK2l"; // 24 chars

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

function buildValidPublicKasPayload(writeSecret = ALICE_SECRET, ownerUid = "") {
  return {
    writeSecret,
    ownerUid,
    groupName: "Kas RT 05 / RW 02",
    description: "Sekretariat Balai Warga RT 05",
    currencyCode: "IDR",
    initialBalance: 500000,
    totalBalance: 1250000,
    totalIncome: 1000000,
    totalExpense: 250000,
    updatedAt: new Date(Date.now() - 1000),
    transactions: [
      {
        id: "tx_1",
        title: "Iuran Warga Blok A",
        category: "Iuran Bulanan",
        type: "income",
        amount: 1000000,
        date: "2026-11-24",
        notes: "Lunas 20 KK",
      },
      {
        id: "tx_2",
        title: "Beli Lampu Jalan",
        category: "Operasional",
        type: "expense",
        amount: 250000,
        date: "2026-11-23",
        notes: "5 pcs lampu LED",
      },
    ],
  };
}

function buildValidGroupPayload(overrides = {}) {
  const now = new Date(Date.now() - 1000);
  return {
    ownerUid: ALICE_UID,
    ownerEmail: ALICE_EMAIL,
    groupName: "Kas RT 05 / RW 02",
    adminName: "Alice Bendahara",
    description: "Balai Warga RT 05",
    initialBalance: 500000,
    currencyCode: "IDR",
    language: "id",
    themeMode: "LIGHT",
    logoUrl: "",
    publicKasId: PUBLIC_KAS_ID,
    writeSecret: ALICE_SECRET,
    publicAutoSync: true,
    publicLastSyncedAt: 0,
    publicBaseUrl: "https://kastransparan.vercel.app",
    memberUids: [ALICE_UID],
    memberEmails: [ALICE_EMAIL],
    adminUids: [ALICE_UID],
    adminEmails: [ALICE_EMAIL],
    members: [
      {
        email: ALICE_EMAIL,
        uid: ALICE_UID,
        displayName: "Alice Bendahara",
        role: "ADMIN",
        status: "ACTIVE",
        addedAtMillis: Date.now() - 2000,
      },
    ],
    createdAt: now,
    updatedAt: now,
    ...overrides,
  };
}

function buildValidGroupTx(uid, email, memberUids, memberEmails, overrides = {}) {
  const now = new Date(Date.now() - 1000);
  return {
    userId: uid,
    groupId: GROUP_ID,
    createdByEmail: email,
    createdByName: email.split("@")[0],
    type: "INCOME",
    title: "Iuran Bulanan",
    amount: 150000,
    category: "Iuran Warga",
    date: "2026-11-24",
    description: "Pembayaran tunai",
    paymentMethod: "Tunai",
    receiptUrl: "",
    status: "ACTIVE",
    voidReason: "",
    memberUids,
    memberEmails,
    createdAt: now,
    updatedAt: now,
    ...overrides,
  };
}

// --- MULTI-ACCOUNT COLLABORATIVE KAS_GROUPS TESTS ---

test("Collaborative Group: unauthenticated and non-member users are denied access", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    await context.firestore().collection("kas_groups").doc(GROUP_ID).set(buildValidGroupPayload());
  });

  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("kas_groups").doc(GROUP_ID).get());
  await assertFails(unauthDb.collection("kas_groups").where("memberUids", "array-contains", ALICE_UID).get());

  const eveDb = testEnv.authenticatedContext(EVE_UID, { email: EVE_EMAIL, email_verified: true }).firestore();
  await assertFails(eveDb.collection("kas_groups").doc(GROUP_ID).get());
  await assertFails(eveDb.collection("kas_groups").where("memberUids", "array-contains", ALICE_UID).get());
});

test("Collaborative Group: creator creates group, invites Editor + Admin (up to 5), rejects 6th member", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID, { email: ALICE_EMAIL, email_verified: true }).firestore();
  const groupRef = aliceDb.collection("kas_groups").doc(GROUP_ID);

  await assertSucceeds(groupRef.set(buildValidGroupPayload()));

  // Add 4 more members (total 5: Alice Admin, Bob Editor, Charlie Admin, user4 Editor, user5 Editor)
  const fiveMembersPayload = {
    memberEmails: [ALICE_EMAIL, BOB_EMAIL, CHARLIE_EMAIL, "u4@gmail.com", "u5@gmail.com"],
    adminEmails: [ALICE_EMAIL, CHARLIE_EMAIL],
    members: [
      { email: ALICE_EMAIL, uid: ALICE_UID, displayName: "Alice", role: "ADMIN", status: "ACTIVE", addedAtMillis: 1000 },
      { email: BOB_EMAIL, uid: "", displayName: "Bob", role: "EDITOR", status: "INVITED", addedAtMillis: 1001 },
      { email: CHARLIE_EMAIL, uid: "", displayName: "Charlie", role: "ADMIN", status: "INVITED", addedAtMillis: 1002 },
      { email: "u4@gmail.com", uid: "", displayName: "User 4", role: "EDITOR", status: "INVITED", addedAtMillis: 1003 },
      { email: "u5@gmail.com", uid: "", displayName: "User 5", role: "EDITOR", status: "INVITED", addedAtMillis: 1004 },
    ],
    updatedAt: new Date(Date.now() - 500),
  };
  await assertSucceeds(groupRef.update(fiveMembersPayload));

  // Attempting to add a 6th member MUST fail due to size() <= 5
  await assertFails(groupRef.update({
    memberEmails: [ALICE_EMAIL, BOB_EMAIL, CHARLIE_EMAIL, "u4@gmail.com", "u5@gmail.com", "u6@gmail.com"],
    members: [
      ...fiveMembersPayload.members,
      { email: "u6@gmail.com", uid: "", displayName: "User 6", role: "EDITOR", status: "INVITED", addedAtMillis: 1005 },
    ],
    updatedAt: new Date(Date.now() - 200),
  }));
});

test("Collaborative Group: invited Editor with verified email claims UID, creates transaction, cannot escalate role or edit team", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    await context.firestore().collection("kas_groups").doc(GROUP_ID).set(buildValidGroupPayload({
      memberEmails: [ALICE_EMAIL, BOB_EMAIL],
      members: [
        { email: ALICE_EMAIL, uid: ALICE_UID, displayName: "Alice", role: "ADMIN", status: "ACTIVE", addedAtMillis: 1000 },
        { email: BOB_EMAIL, uid: "", displayName: "Bob", role: "EDITOR", status: "INVITED", addedAtMillis: 1001 },
      ],
    }));
  });

  // Unverified email spoofing MUST be denied
  const spoofedBobDb = testEnv.authenticatedContext(EVE_UID, { email: BOB_EMAIL, email_verified: false }).firestore();
  await assertFails(
    spoofedBobDb.collection("kas_groups").where("memberEmails", "array-contains", BOB_EMAIL).get()
  );

  // Verified Bob discovers his invite by email
  const bobDb = testEnv.authenticatedContext(BOB_UID, { email: BOB_EMAIL, email_verified: true }).firestore();
  const groupRef = bobDb.collection("kas_groups").doc(GROUP_ID);
  await assertSucceeds(
    bobDb.collection("kas_groups").where("memberEmails", "array-contains", BOB_EMAIL).get()
  );

  // Bob CANNOT escalate himself into adminUids/adminEmails while claiming
  await assertFails(groupRef.update({
    memberUids: [ALICE_UID, BOB_UID],
    adminUids: [ALICE_UID, BOB_UID],
    members: [
      { email: ALICE_EMAIL, uid: ALICE_UID, displayName: "Alice", role: "ADMIN", status: "ACTIVE", addedAtMillis: 1000 },
      { email: BOB_EMAIL, uid: BOB_UID, displayName: "Bob", role: "ADMIN", status: "ACTIVE", addedAtMillis: 1001 },
    ],
    updatedAt: new Date(Date.now() - 500),
  }));

  // Bob claims his UID cleanly as EDITOR
  await assertSucceeds(groupRef.update({
    memberUids: [ALICE_UID, BOB_UID],
    members: [
      { email: ALICE_EMAIL, uid: ALICE_UID, displayName: "Alice", role: "ADMIN", status: "ACTIVE", addedAtMillis: 1000 },
      { email: BOB_EMAIL, uid: BOB_UID, displayName: "Bob", role: "EDITOR", status: "ACTIVE", addedAtMillis: 1001 },
    ],
    updatedAt: new Date(Date.now() - 500),
  }));

  // Editor Bob CANNOT modify groupName, initialBalance, or memberEmails
  await assertFails(groupRef.update({
    initialBalance: 9999999,
    updatedAt: new Date(Date.now() - 400),
  }));
  await assertFails(groupRef.update({
    memberEmails: [ALICE_EMAIL, BOB_EMAIL, EVE_EMAIL],
    updatedAt: new Date(Date.now() - 400),
  }));

  // Editor Bob CAN create and edit transactions in the group and update publicLastSyncedAt / lastAutoBackupAt
  const txRef = groupRef.collection("transactions").doc("tx_bob_1");
  await assertSucceeds(txRef.set(buildValidGroupTx(BOB_UID, BOB_EMAIL, [ALICE_UID, BOB_UID], [ALICE_EMAIL, BOB_EMAIL])));
  await assertSucceeds(txRef.update({
    amount: 200000,
    updatedAt: new Date(Date.now() - 300),
  }));
  await assertSucceeds(groupRef.update({
    publicLastSyncedAt: Date.now() - 300,
    lastAutoBackupAt: Date.now() - 250,
    updatedAt: new Date(Date.now() - 250),
  }));

  // Admin Alice CAN update autoBackupEnabled and exportPreferences, while invalid keys fail
  const aliceDbCheck = testEnv.authenticatedContext(ALICE_UID, { email: ALICE_EMAIL, email_verified: true }).firestore();
  await assertSucceeds(aliceDbCheck.collection("kas_groups").doc(GROUP_ID).update({
    autoBackupEnabled: true,
    lastAutoBackupAt: Date.now() - 200,
    exportPreferences: {
      showShareImage: true,
      showSharePdf: true,
      showShareExcel: true,
      excelColumnMode: "COMPACT",
      showShareDoc: true,
    },
    updatedAt: new Date(Date.now() - 200),
  }));
  await assertFails(aliceDbCheck.collection("kas_groups").doc(GROUP_ID).update({
    exportPreferences: {
      excelColumnMode: "INVALID_MODE",
    },
    updatedAt: new Date(Date.now() - 100),
  }));

  // Editor Bob CANNOT delete transactions (only Admins can delete)
  await assertFails(txRef.delete());

  // Both Alice and Bob can list group transactions via memberUids filter
  const aliceDb = testEnv.authenticatedContext(ALICE_UID, { email: ALICE_EMAIL, email_verified: true }).firestore();
  await assertSucceeds(
    aliceDb.collection("kas_groups").doc(GROUP_ID).collection("transactions")
      .where("memberUids", "array-contains", ALICE_UID).get()
  );
  await assertSucceeds(
    bobDb.collection("kas_groups").doc(GROUP_ID).collection("transactions")
      .where("memberUids", "array-contains", BOB_UID).get()
  );
});

test("Collaborative Group: removing a member immediately revokes their access to transactions", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    const db = context.firestore();
    await db.collection("kas_groups").doc(GROUP_ID).set(buildValidGroupPayload({
      memberUids: [ALICE_UID, BOB_UID],
      memberEmails: [ALICE_EMAIL, BOB_EMAIL],
      members: [
        { email: ALICE_EMAIL, uid: ALICE_UID, displayName: "Alice", role: "ADMIN", status: "ACTIVE", addedAtMillis: 1000 },
        { email: BOB_EMAIL, uid: BOB_UID, displayName: "Bob", role: "EDITOR", status: "ACTIVE", addedAtMillis: 1001 },
      ],
    }));
    await db.collection("kas_groups").doc(GROUP_ID).collection("transactions").doc("tx_1").set(
      buildValidGroupTx(ALICE_UID, ALICE_EMAIL, [ALICE_UID, BOB_UID], [ALICE_EMAIL, BOB_EMAIL])
    );
  });

  const aliceDb = testEnv.authenticatedContext(ALICE_UID, { email: ALICE_EMAIL, email_verified: true }).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID, { email: BOB_EMAIL, email_verified: true }).firestore();

  // Alice removes Bob from the group and syncs tx_1
  await assertSucceeds(aliceDb.collection("kas_groups").doc(GROUP_ID).update({
    memberUids: [ALICE_UID],
    memberEmails: [ALICE_EMAIL],
    members: [
      { email: ALICE_EMAIL, uid: ALICE_UID, displayName: "Alice", role: "ADMIN", status: "ACTIVE", addedAtMillis: 1000 },
    ],
    updatedAt: new Date(Date.now() - 200),
  }));
  await assertSucceeds(aliceDb.collection("kas_groups").doc(GROUP_ID).collection("transactions").doc("tx_1").update({
    memberUids: [ALICE_UID],
    memberEmails: [ALICE_EMAIL],
    updatedAt: new Date(Date.now() - 200),
  }));

  // Bob immediately fails to create or update transactions even if he tries to write a tx claiming he's a member
  await assertFails(
    bobDb.collection("kas_groups").doc(GROUP_ID).collection("transactions").doc("tx_hijack").set(
      buildValidGroupTx(BOB_UID, BOB_EMAIL, [BOB_UID], [BOB_EMAIL])
    )
  );
  await assertFails(
    bobDb.collection("kas_groups").doc(GROUP_ID).collection("transactions").doc("tx_1").get()
  );
});

// --- EXISTING PRIVATE LEDGER TESTS ---

test("Unauthenticated user: cannot read private transactions", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("transactions").get());
});

test("Authenticated user: cannot read another user's private transactions", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    await context.firestore().collection("users").doc(ALICE_UID).collection("transactions").doc("tx_1").set({
      userId: ALICE_UID,
      type: "INCOME",
      title: "Kas Masuk",
      amount: 100000,
      category: "Iuran",
      date: "2026-11-01",
      status: "ACTIVE",
      createdAt: new Date(Date.now() - 1000),
    });
  });

  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("transactions").doc("tx_1").get());
});

test("Authenticated user: can read own private transactions", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    await context.firestore().collection("users").doc(ALICE_UID).collection("transactions").doc("tx_1").set({
      userId: ALICE_UID,
      type: "INCOME",
      title: "Kas Masuk",
      amount: 100000,
      category: "Iuran",
      date: "2026-11-01",
      status: "ACTIVE",
      createdAt: new Date(Date.now() - 1000),
    });
  });

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertSucceeds(aliceDb.collection("users").doc(ALICE_UID).collection("transactions").doc("tx_1").get());
});

test("Authenticated user: cannot create transaction with invalid negative amount", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(aliceDb.collection("users").doc(ALICE_UID).collection("transactions").doc("tx_2").set({
    userId: ALICE_UID,
    type: "INCOME",
    title: "Negative",
    amount: -500,
    category: "Iuran",
    date: "2026-11-01",
    status: "ACTIVE",
    createdAt: new Date(Date.now() - 1000),
  }));
});

// --- PUBLIC_KAS (SHARED GROUP + WRITE SECRET PROTECTION) TESTS ---

test("Collaborator with matching writeSecret: can create and update public_kas", async () => {
  const bobDb = testEnv.authenticatedContext(BOB_UID, { email: BOB_EMAIL, email_verified: true }).firestore();
  const payload = buildValidPublicKasPayload(ALICE_SECRET, ALICE_UID);

  await assertSucceeds(bobDb.collection("public_kas").doc(PUBLIC_KAS_ID).set(payload));

  const updated = {
    ...payload,
    totalBalance: 1350000,
    totalIncome: 1100000,
    updatedAt: new Date(Date.now() - 500),
  };
  await assertSucceeds(bobDb.collection("public_kas").doc(PUBLIC_KAS_ID).set(updated));
});

test("Unauthenticated citizen: can GET by exact ID, but CANNOT LIST or DELETE", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    await context.firestore().collection("public_kas").doc(PUBLIC_KAS_ID).set(buildValidPublicKasPayload(ALICE_SECRET));
  });

  const unauthDb = testEnv.unauthenticatedContext().firestore();

  await assertSucceeds(unauthDb.collection("public_kas").doc(PUBLIC_KAS_ID).get());
  await assertFails(unauthDb.collection("public_kas").get());
  await assertFails(unauthDb.collection("public_kas").doc(PUBLIC_KAS_ID).delete());
});

test("Group isolation: another device with wrong or missing writeSecret CANNOT overwrite existing public_kas", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    await context.firestore().collection("public_kas").doc(PUBLIC_KAS_ID).set(buildValidPublicKasPayload(ALICE_SECRET));
  });

  const otherDeviceDb = testEnv.unauthenticatedContext().firestore();

  await assertFails(
    otherDeviceDb.collection("public_kas").doc(PUBLIC_KAS_ID).set(buildValidPublicKasPayload(WRONG_SECRET))
  );

  const noSecretPayload = buildValidPublicKasPayload(ALICE_SECRET);
  delete noSecretPayload.writeSecret;
  await assertFails(
    otherDeviceDb.collection("public_kas").doc(PUBLIC_KAS_ID).set(noSecretPayload)
  );
});

test("Schema validation: rejects short writeSecret, groupName > 120 chars, ghost fields, invalid ID, future timestamp, negative totals", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();

  await assertFails(unauthDb.collection("public_kas").doc(PUBLIC_KAS_ID).set(buildValidPublicKasPayload("short123")));

  await assertFails(unauthDb.collection("public_kas").doc(PUBLIC_KAS_ID).set({
    ...buildValidPublicKasPayload(ALICE_SECRET),
    groupName: "A".repeat(121),
  }));

  await assertFails(unauthDb.collection("public_kas").doc("bad_id_123").set(buildValidPublicKasPayload(ALICE_SECRET)));

  await assertFails(unauthDb.collection("public_kas").doc(PUBLIC_KAS_ID).set({
    ...buildValidPublicKasPayload(ALICE_SECRET),
    isAdmin: true,
  }));

  await assertFails(unauthDb.collection("public_kas").doc(PUBLIC_KAS_ID).set({
    ...buildValidPublicKasPayload(ALICE_SECRET),
    updatedAt: new Date(Date.now() + 60000),
  }));

  await assertFails(unauthDb.collection("public_kas").doc(PUBLIC_KAS_ID).set({
    ...buildValidPublicKasPayload(ALICE_SECRET),
    totalIncome: -100,
  }));
});
