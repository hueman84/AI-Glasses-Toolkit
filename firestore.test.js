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
const BOB_UID = "bob_456";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function validNotePayload(uid, overrides = {}) {
  const ts = new Date(Date.now() - 2000);
  return {
    userId: uid,
    title: "Q4 Smart Glasses Sync",
    summary: "Discussed unifying Muse Call, Gemini Live, and Meeting Notes.",
    keyPoints: ["Single MediaSession prevents Bluetooth focus conflicts"],
    actionItems: ["Verify double-swipe hangup behavior"],
    transcript: "Speaker 1: Let's combine the two apps into AI Glasses Toolkit.",
    durationSec: 185,
    audioSource: "GLASSES_MIC",
    triggerOrigin: "GLASSES_GESTURE",
    createdAt: ts,
    updatedAt: ts,
    ...overrides,
  };
}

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

test("Unauthenticated user cannot read or write meeting_notes", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("meeting_notes").get()
  );
  await assertFails(
    unauthDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("meeting_notes")
      .doc("note_1")
      .set(validNotePayload(ALICE_UID))
  );
});

test("Authenticated owner can create, list, get, update title/summary, and delete", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const noteRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("meeting_notes")
    .doc("note_1");

  await assertSucceeds(noteRef.set(validNotePayload(ALICE_UID)));

  // Verify Microsoft Teams and Google Meet dual-stream audioSource values succeed
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("meeting_notes")
      .doc("teams_note_1")
      .set(validNotePayload(ALICE_UID, { audioSource: "TEAMS_DUAL_STREAM" }))
  );
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("meeting_notes")
      .doc("meet_note_1")
      .set(validNotePayload(ALICE_UID, { audioSource: "GOOGLE_MEET_DUAL_STREAM" }))
  );

  // Matches Kotlin MeetingNotesRepository.observeNotes(userId)
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("meeting_notes")
      .orderBy("createdAt", "desc")
      .get()
  );

  await assertSucceeds(noteRef.get());

  // Matches Kotlin MeetingNotesRepository.renameNote(...)
  await assertSucceeds(
    noteRef.update({
      title: "AI Glasses Architecture Sync",
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Matches Kotlin MeetingNotesRepository.updateNoteContent(...)
  await assertSucceeds(
    noteRef.update({
      title: "AI Glasses Architecture Final",
      summary: "Updated executive summary.",
      keyPoints: ["Merged bridge and meeting notes"],
      actionItems: ["Ship AI Glasses Toolkit"],
      updatedAt: new Date(Date.now() - 250),
    })
  );

  await assertSucceeds(noteRef.delete());
});

test("Cross-user isolation blocks Bob from reading, writing, or deleting Alice's notes", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await ctx
      .firestore()
      .collection("users")
      .doc(ALICE_UID)
      .collection("meeting_notes")
      .doc("alice_note")
      .set(validNotePayload(ALICE_UID));
  });

  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const aliceNotesCol = bobDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("meeting_notes");

  await assertFails(aliceNotesCol.get());
  await assertFails(aliceNotesCol.doc("alice_note").get());
  await assertFails(
    aliceNotesCol.doc("alice_note").update({
      title: "Hijacked",
      updatedAt: new Date(Date.now() - 500),
    })
  );
  await assertFails(aliceNotesCol.doc("alice_note").delete());
  await assertFails(
    aliceNotesCol.doc("spoof_note").set(validNotePayload(BOB_UID))
  );
});

test("Rejects shadow fields, @DocumentId id field, immutable field mutations, future timestamps, and invalid enums", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const notesCol = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("meeting_notes");

  // Extra @DocumentId 'id' key must fail
  await assertFails(
    notesCol.doc("bad_id_field").set(
      validNotePayload(ALICE_UID, { id: "bad_id_field" })
    )
  );

  // Ghost field must fail
  await assertFails(
    notesCol.doc("ghost_field").set(
      validNotePayload(ALICE_UID, { isVerified: true })
    )
  );

  // Future timestamp must fail
  await assertFails(
    notesCol.doc("future_ts").set(
      validNotePayload(ALICE_UID, {
        createdAt: new Date(Date.now() + 120000),
        updatedAt: new Date(Date.now() + 120000),
      })
    )
  );

  // Invalid audioSource enum must fail
  await assertFails(
    notesCol.doc("bad_enum").set(
      validNotePayload(ALICE_UID, { audioSource: "UNKNOWN_MIC" })
    )
  );

  // Empty title must fail
  await assertFails(
    notesCol.doc("empty_title").set(validNotePayload(ALICE_UID, { title: "" }))
  );

  // Create valid doc then test immutable field tampering on update
  await assertSucceeds(notesCol.doc("valid_note").set(validNotePayload(ALICE_UID)));

  await assertFails(
    notesCol.doc("valid_note").update({
      createdAt: new Date(Date.now() - 100),
      updatedAt: new Date(Date.now() - 100),
    })
  );

  await assertFails(
    notesCol.doc("valid_note").update({
      userId: BOB_UID,
      updatedAt: new Date(Date.now() - 100),
    })
  );

  await assertFails(
    notesCol.doc("valid_note").update({
      transcript: "Tampered transcript not in update allowlist",
      updatedAt: new Date(Date.now() - 100),
    })
  );
});
