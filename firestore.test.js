const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ADMIN_UID = "admin_001";
const ADMIN_EMAIL = "ssanjaymurmu6@gmail.com";
const USER_UID = "viewer_002";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function validVideoPayload(uid, overrides = {}) {
  const now = new Date(Date.now() - 5000);
  return {
    title: "All Crazy Episode 1",
    synopsis: "Online streaming premiere synced in real time.",
    genre: "Action",
    releaseYear: 2026,
    durationSeconds: 720,
    requiredTier: "FREE",
    contentType: "SERIES",
    streamUrl: "https://storage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4",
    accentHex: 0xFFE5A93C,
    rating: "8.9",
    director: "All Crazy Studio",
    castList: ["Hindi Voice Cast"],
    featured: true,
    original: true,
    awardWinner: false,
    qualityTag: "1080p HD",
    tags: ["action", "hindi"],
    thumbnailUrl: "",
    published: true,
    updatedByUid: uid,
    createdAt: now,
    updatedAt: now,
    ...overrides,
  };
}

function validEpisodePayload(uid, seriesId, overrides = {}) {
  const now = new Date(Date.now() - 5000);
  return {
    seriesId,
    episodeNumber: 1,
    title: "Episode 1",
    durationSeconds: 720,
    synopsis: "First episode streamed online.",
    streamUrl: "https://storage.googleapis.com/gtv-videos-bucket/sample/ForBiggerBlazes.mp4",
    published: true,
    updatedByUid: uid,
    createdAt: now,
    updatedAt: now,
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
  if (testEnv) await testEnv.cleanup();
});

beforeEach(async () => {
  if (testEnv) await testEnv.clearFirestore();
});

test("Unauthenticated user cannot read or write catalog", async () => {
  const unauth = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauth.collection("catalog_videos").where("published", "==", true).get());
  await assertFails(unauth.collection("catalog_videos").doc("vid_1").set(validVideoPayload(ADMIN_UID)));
});

test("Regular signed-in user can stream published catalog but cannot write", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await ctx.firestore().collection("catalog_videos").doc("vid_1").set(validVideoPayload(ADMIN_UID));
  });
  const viewer = testEnv.authenticatedContext(USER_UID, { email: "viewer@gmail.com", email_verified: true }).firestore();
  await assertSucceeds(viewer.collection("catalog_videos").where("published", "==", true).get());
  await assertFails(viewer.collection("catalog_videos").get());
  await assertFails(viewer.collection("catalog_videos").doc("vid_2").set(validVideoPayload(USER_UID)));
  await assertFails(viewer.collection("catalog_videos").doc("vid_1").update({ title: "Hacked" }));
  await assertFails(viewer.collection("catalog_videos").doc("vid_1").delete());
});

test("Spoofed unverified admin email is rejected", async () => {
  const spoof = testEnv.authenticatedContext("spoof_uid", { email: ADMIN_EMAIL, email_verified: false }).firestore();
  await assertFails(spoof.collection("catalog_videos").doc("vid_1").set(validVideoPayload("spoof_uid")));
});

test("Verified admin can create, update, and delete videos and episodes", async () => {
  const admin = testEnv.authenticatedContext(ADMIN_UID, { email: ADMIN_EMAIL, email_verified: true }).firestore();
  await assertSucceeds(admin.collection("catalog_videos").doc("vid_1").set(validVideoPayload(ADMIN_UID)));
  await assertSucceeds(
    admin.collection("catalog_videos").doc("vid_1").update({
      title: "Updated Title",
      updatedByUid: ADMIN_UID,
      updatedAt: new Date(Date.now() - 1000),
    })
  );
  // Reject local file:// URL for online streaming
  await assertFails(
    admin.collection("catalog_videos").doc("vid_local").set(
      validVideoPayload(ADMIN_UID, { streamUrl: "file:///data/user/0/app/video.mp4" })
    )
  );
  // Reject future timestamp
  await assertFails(
    admin.collection("catalog_videos").doc("vid_future").set(
      validVideoPayload(ADMIN_UID, { updatedAt: new Date(Date.now() + 60000) })
    )
  );
  // Reject ghost field
  await assertFails(
    admin.collection("catalog_videos").doc("vid_ghost").set(
      validVideoPayload(ADMIN_UID, { isVerified: true })
    )
  );
  // Episode requires existing parent video
  await assertFails(
    admin.collection("catalog_episodes").doc("ep_orphan").set(validEpisodePayload(ADMIN_UID, "missing_vid"))
  );
  await assertSucceeds(
    admin.collection("catalog_episodes").doc("ep_1").set(validEpisodePayload(ADMIN_UID, "vid_1"))
  );
  await assertSucceeds(admin.collection("catalog_episodes").doc("ep_1").delete());
  await assertSucceeds(admin.collection("catalog_videos").doc("vid_1").delete());
});

test("User can sync own playback quality and downloads but cannot access another user", async () => {
  const userA = testEnv.authenticatedContext("user_a", { email: "a@gmail.com", email_verified: true }).firestore();
  const userB = testEnv.authenticatedContext("user_b", { email: "b@gmail.com", email_verified: true }).firestore();
  const now = new Date(Date.now() - 3000);

  await assertSucceeds(
    userA.collection("users").doc("user_a").collection("preferences").doc("playback").set({
      videoQuality: "HD_720P",
      downloadQuality: "SD_480P",
      lastVideoId: "vid_1",
      ownerUid: "user_a",
      createdAt: now,
      updatedAt: now,
    })
  );
  await assertSucceeds(
    userA.collection("users").doc("user_a").collection("preferences").doc("playback").update({
      videoQuality: "LOW_360P",
      updatedAt: new Date(Date.now() - 1000),
    })
  );
  await assertFails(
    userB.collection("users").doc("user_a").collection("preferences").doc("playback").get()
  );
  await assertFails(
    userB.collection("users").doc("user_a").collection("preferences").doc("playback").update({
      videoQuality: "FHD_1080P",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertSucceeds(
    userA.collection("users").doc("user_a").collection("downloads").doc("vid_1").set({
      videoId: "vid_1",
      videoTitle: "Obsidian Meridian",
      quality: "UHD_4K",
      qualityLabel: "4K",
      status: "DOWNLOADING",
      progressPercent: 45,
      downloadedBytes: 3500000,
      totalBytes: 7300000,
      ownerUid: "user_a",
      createdAt: now,
      updatedAt: now,
    })
  );
  await assertSucceeds(
    userA.collection("users").doc("user_a").collection("preferences").doc("playback").update({
      videoQuality: "UHD_4K",
      downloadQuality: "UHD_4K",
      updatedAt: new Date(Date.now() - 500),
    })
  );
  await assertFails(
    userB.collection("users").doc("user_a").collection("downloads").get()
  );
});

test("User profile enforces FREE on self-create; only Admin can grant membership and expiry", async () => {
  const admin = testEnv.authenticatedContext(ADMIN_UID, { email: ADMIN_EMAIL, email_verified: true }).firestore();
  const userA = testEnv.authenticatedContext("user_a", { email: "usera@gmail.com", email_verified: true }).firestore();
  const userB = testEnv.authenticatedContext("user_b", { email: "userb@gmail.com", email_verified: true }).firestore();
  const now = new Date(Date.now() - 2000);
  const expiresAt = Date.now() + 30 * 24 * 60 * 60 * 1000;

  // User cannot self-create with PREMIER
  await assertFails(
    userA.collection("users").doc("user_a").set({
      ownerUid: "user_a",
      displayName: "User A",
      email: "usera@gmail.com",
      gmailVerified: true,
      activeTier: "PREMIER",
      billingCycle: "MONTHLY",
      membershipStartedAtMillis: 0,
      membershipExpiresAtMillis: expiresAt,
      lastLoginAtMillis: Date.now(),
      createdAt: now,
      updatedAt: now,
    })
  );

  // User creates FREE profile
  await assertSucceeds(
    userA.collection("users").doc("user_a").set({
      ownerUid: "user_a",
      displayName: "User A",
      email: "usera@gmail.com",
      gmailVerified: true,
      activeTier: "FREE",
      billingCycle: "MONTHLY",
      membershipStartedAtMillis: 0,
      membershipExpiresAtMillis: 0,
      lastLoginAtMillis: Date.now(),
      createdAt: now,
      updatedAt: now,
    })
  );

  // User cannot self-upgrade tier
  await assertFails(
    userA.collection("users").doc("user_a").update({
      activeTier: "PLUS",
      membershipExpiresAtMillis: expiresAt,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // User B cannot read User A
  await assertFails(userB.collection("users").doc("user_a").get());

  // Admin can read, list, and set tier + expiry
  await assertSucceeds(admin.collection("users").doc("user_a").get());
  await assertSucceeds(admin.collection("users").get());
  await assertSucceeds(
    admin.collection("users").doc("user_a").update({
      activeTier: "PLUS",
      billingCycle: "MONTHLY",
      membershipStartedAtMillis: Date.now(),
      membershipExpiresAtMillis: expiresAt,
      updatedAt: new Date(Date.now() - 500),
    })
  );
});

test("Payment requests enforce PENDING for users and Admin-only approvals", async () => {
  const admin = testEnv.authenticatedContext(ADMIN_UID, { email: ADMIN_EMAIL, email_verified: true }).firestore();
  const userA = testEnv.authenticatedContext("user_a", { email: "usera@gmail.com", email_verified: true }).firestore();
  const userB = testEnv.authenticatedContext("user_b", { email: "userb@gmail.com", email_verified: true }).firestore();
  const now = new Date(Date.now() - 2000);
  const expiresAt = Date.now() + 30 * 24 * 60 * 60 * 1000;

  // User cannot create pre-approved payment
  await assertFails(
    userA.collection("payment_requests").doc("pay_bad").set({
      ownerUid: "user_a",
      userName: "User A",
      userEmail: "usera@gmail.com",
      requestedTier: "PLUS",
      billingCycle: "MONTHLY",
      amountDisplay: "₹149",
      currencyCode: "INR",
      upiRefId: "UTR1234567890",
      status: "APPROVED",
      membershipExpiresAtMillis: expiresAt,
      reviewedByEmail: ADMIN_EMAIL,
      createdAt: now,
      updatedAt: now,
    })
  );

  // User creates PENDING payment
  await assertSucceeds(
    userA.collection("payment_requests").doc("pay_1").set({
      ownerUid: "user_a",
      userName: "User A",
      userEmail: "usera@gmail.com",
      requestedTier: "PLUS",
      billingCycle: "MONTHLY",
      amountDisplay: "₹149",
      currencyCode: "INR",
      upiRefId: "UTR1234567890",
      status: "PENDING",
      membershipExpiresAtMillis: 0,
      reviewedByEmail: "",
      createdAt: now,
      updatedAt: now,
    })
  );

  // User queries own payments only
  await assertSucceeds(userA.collection("payment_requests").where("ownerUid", "==", "user_a").get());
  await assertFails(userB.collection("payment_requests").doc("pay_1").get());
  await assertFails(userA.collection("payment_requests").doc("pay_1").update({
    status: "APPROVED",
    membershipExpiresAtMillis: expiresAt,
    reviewedByEmail: ADMIN_EMAIL,
    updatedAt: new Date(Date.now() - 500),
  }));

  // Admin approves and sets expiry
  await assertSucceeds(admin.collection("payment_requests").doc("pay_1").update({
    status: "APPROVED",
    membershipExpiresAtMillis: expiresAt,
    reviewedByEmail: ADMIN_EMAIL,
    updatedAt: new Date(Date.now() - 500),
  }));
});

test("Watch history is readable by owner and Admin; Admin history is Admin-only append-only", async () => {
  const admin = testEnv.authenticatedContext(ADMIN_UID, { email: ADMIN_EMAIL, email_verified: true }).firestore();
  const userA = testEnv.authenticatedContext("user_a", { email: "usera@gmail.com", email_verified: true }).firestore();
  const now = new Date(Date.now() - 2000);

  await assertSucceeds(
    userA.collection("users").doc("user_a").collection("watch_history").doc("vid_1").set({
      ownerUid: "user_a",
      videoId: "vid_1",
      videoTitle: "Obsidian Meridian",
      genre: "Sci-Fi",
      positionMs: 12000,
      durationMs: 60000,
      completed: false,
      lastWatchedAtMillis: Date.now(),
      createdAt: now,
      updatedAt: now,
    })
  );
  await assertSucceeds(admin.collection("users").doc("user_a").collection("watch_history").get());

  await assertFails(
    userA.collection("admin_history").doc("evt_1").set({
      actorUid: "user_a",
      actorEmail: "usera@gmail.com",
      actionType: "ADMIN_LOGIN",
      title: "Fake login",
      details: "",
      targetUserEmail: "",
      createdAt: now,
    })
  );
  await assertSucceeds(
    admin.collection("admin_history").doc("evt_1").set({
      actorUid: ADMIN_UID,
      actorEmail: ADMIN_EMAIL,
      actionType: "PAYMENT_APPROVED",
      title: "Approved PLUS",
      details: "Granted 30 days",
      targetUserEmail: "usera@gmail.com",
      createdAt: now,
    })
  );
  await assertFails(admin.collection("admin_history").doc("evt_1").update({ title: "Tampered" }));
  await assertFails(userA.collection("admin_history").get());
});

test("Permanent sign-up/login metadata and immutable auth_events enforce zero-trust isolation", async () => {
  const admin = testEnv.authenticatedContext(ADMIN_UID, { email: ADMIN_EMAIL, email_verified: true }).firestore();
  const userA = testEnv.authenticatedContext("user_a", { email: "usera@gmail.com", email_verified: true }).firestore();
  const userB = testEnv.authenticatedContext("user_b", { email: "userb@gmail.com", email_verified: true }).firestore();
  const now = new Date(Date.now() - 2000);
  const signUpMs = Date.now() - 60000;

  // Reject DISABLED status or loginCount != 1 on initial signup
  await assertFails(
    userA.collection("users").doc("user_a").set({
      ownerUid: "user_a",
      displayName: "User A",
      email: "usera@gmail.com",
      gmailVerified: true,
      activeTier: "FREE",
      billingCycle: "MONTHLY",
      membershipStartedAtMillis: 0,
      membershipExpiresAtMillis: 0,
      lastLoginAtMillis: signUpMs,
      signUpAtMillis: signUpMs,
      loginCount: 1,
      lastAuthMethod: "GOOGLE",
      accountStatus: "DISABLED",
      photoUrl: "",
      createdAt: now,
      updatedAt: now,
    })
  );

  // Valid permanent sign-up record
  await assertSucceeds(
    userA.collection("users").doc("user_a").set({
      ownerUid: "user_a",
      displayName: "User A",
      email: "usera@gmail.com",
      gmailVerified: true,
      activeTier: "FREE",
      billingCycle: "MONTHLY",
      membershipStartedAtMillis: 0,
      membershipExpiresAtMillis: 0,
      lastLoginAtMillis: signUpMs,
      signUpAtMillis: signUpMs,
      loginCount: 1,
      lastAuthMethod: "GOOGLE",
      accountStatus: "ACTIVE",
      photoUrl: "https://lh3.googleusercontent.com/a/example",
      createdAt: now,
      updatedAt: now,
    })
  );

  // Owner login increment succeeds; signUpAtMillis change and loginCount decrement fail
  await assertSucceeds(
    userA.collection("users").doc("user_a").update({
      loginCount: 2,
      lastLoginAtMillis: Date.now(),
      updatedAt: new Date(Date.now() - 500),
    })
  );
  await assertFails(
    userA.collection("users").doc("user_a").update({
      loginCount: 1,
      updatedAt: new Date(Date.now() - 500),
    })
  );
  await assertFails(
    userA.collection("users").doc("user_a").update({
      signUpAtMillis: Date.now(),
      updatedAt: new Date(Date.now() - 500),
    })
  );
  // Owner cannot self-modify accountStatus
  await assertFails(
    userA.collection("users").doc("user_a").update({
      accountStatus: "DISABLED",
      updatedAt: new Date(Date.now() - 500),
    })
  );
  // Admin can update accountStatus
  await assertSucceeds(
    admin.collection("users").doc("user_a").update({
      accountStatus: "DISABLED",
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Immutable auth_events: owner creates SIGNUP/LOGIN, owner & admin read, cross-user denied, update denied
  const evtRef = userA.collection("users").doc("user_a").collection("auth_events").doc("evt_signup_1");
  await assertSucceeds(
    evtRef.set({
      ownerUid: "user_a",
      email: "usera@gmail.com",
      displayName: "User A",
      eventType: "SIGNUP",
      authMethod: "GOOGLE",
      deviceLabel: "Android · Pixel",
      eventAtMillis: signUpMs,
      createdAt: now,
    })
  );
  await assertSucceeds(userA.collection("users").doc("user_a").collection("auth_events").get());
  await assertSucceeds(admin.collection("users").doc("user_a").collection("auth_events").get());
  await assertFails(userB.collection("users").doc("user_a").collection("auth_events").get());
  await assertFails(evtRef.update({ eventType: "LOGIN" }));
  await assertFails(evtRef.delete());
  await assertSucceeds(admin.collection("users").doc("user_a").collection("auth_events").doc("evt_signup_1").delete());
});


