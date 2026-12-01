# NOTES — per-user redemption limit

## What I changed and why

**Model.** I added a new column, `campaign.max_redemptions_per_user INT NOT NULL DEFAULT 2`. A `CHECK (>= 1)` stops anyone setting a limit that blocks every user. The column default means existing campaigns get 2 without any change to their data. The `Campaign` entity maps the column.

**Enforcement.** This is in `VoucherService.redeem`, after the existing active and stock checks:
- It counts the user's redemptions in the campaign and rejects the redeem if the count is already at the limit.
- The rejection uses the same shape as the other failures (HTTP 200, `result: FAILED`, a message that names the limit), so the storefront needs no change.
- **What counts:** every redemption row whose voucher has **not** since been voided. I read a void as a reversal. With the seed data, `user-99` has one redeemed voucher and one voided voucher on campaign 1, so they can redeem one more. This is a product decision; see Open questions.

**Concurrency.** I first wrote the check as a plain read followed by a write. Then I added a test that fires 12 parallel redeems by one user against a limit of 2: **all 12 succeeded.** The fix:
- `redeem` is now `@Transactional` and loads the campaign with `PESSIMISTIC_WRITE` (`SELECT … FOR UPDATE`) before counting. Redeems in the same campaign now run one at a time in the database, so the count and the insert cannot interleave.
- Side effect: this also fixes lost updates on `remaining_stock`. The test checks that too.
- The lock is held in the database, not in the JVM, so it still works with more than one app instance, as long as they share a database.

**Audit call moved to after commit.** `AuditClient` makes an HTTP call with no timeout. Inside the new transaction it would run while the campaign lock is held, so one slow audit call would stall every redeem in that campaign. It now runs in an `afterCommit` hook. Behaviour is otherwise unchanged: the event is still best effort and failures are still only logged.

**Index.** `redemption(campaign_id, user_id)` supports the count query that now runs on every redeem.

**Tests.** `RedemptionLimitTest` has 8 tests:
- default limit is 2
- a campaign's own limit is respected
- the limit is per user
- the limit is per campaign
- a rejected redeem leaves the voucher and stock untouched
- a voided redemption doesn't count
- the seeded `user-99` case
- the concurrent same-user case

Each test creates its own campaign, so the tests don't depend on each other.

## What I noticed but deliberately did not change

- **Same voucher, two users, at the same time.** The voucher is read before the campaign lock is taken, and its status check uses that early copy. Two users redeeming the *same code* at once can both succeed. This doesn't break the per-user limit, so I left it. The fix is small: lock or refresh the voucher after the campaign lock, or use `UPDATE voucher SET status='REDEEMED' WHERE id=? AND status='ACTIVE'` and check the number of rows updated.
- **`userId` is a plain query parameter that nobody checks.** The limit is only as strong as the caller's identity: anyone who can call the endpoint can pass any `userId`. That needs to be fixed at the API or auth layer, not in this feature.
- **`void`** has no transaction and no auth. It voids redeemed vouchers too and never returns stock. Combined with my "voids don't count" rule, voiding also gives the user back a slot under their limit. Product needs to confirm that this is intended.
- **`AuditClient`** has an API key hard-coded in the source and sends it in the request body. It has no timeouts, and failed events are dropped, with a log line that doesn't include the cause. The key should move to configuration or a secret store and be rotated, and the client should get timeouts plus an outbox or retry.
- **Errors are HTTP 200 with `result: FAILED`.** `findById(...).get()` turns a missing campaign into a 500. I kept the existing contract rather than change it for the storefront.
- **`schema.sql` drops and recreates the tables on every boot** (`sql.init.mode: always`), and there is no migration tool. A real deploy of this feature needs `ALTER TABLE campaign ADD COLUMN max_redemptions_per_user INT NOT NULL DEFAULT 2` through Flyway or Liquibase.
- **Other smaller issues:**
  - `CampaignStatsService` runs one query per voucher, and its redeemed count includes voided vouchers.
  - No foreign keys, and no unique constraint on `voucher.code`.
  - Status is a plain string, not an enum.
  - Field injection, and `java.util.Date`.
- **The lock serialises one campaign.** A big flash sale on a single campaign is limited by one database row. That's fine at this scale. Next step below if it isn't.

## What I'd do next with another day

1. Fix the same-voucher race with a conditional update, and test it the same way as the same-user race.
2. Add Flyway with a real migration for the new column, and stop the drop-and-recreate on boot.
3. Return proper HTTP status codes (409 or 422) with a machine-readable reason code such as `USER_LIMIT_REACHED`, coordinated with the storefront.
4. Add an idempotency key on redeem, so a retried request isn't counted twice.
5. Add an admin path to set or change a campaign's limit. Today it's database only.
6. If the campaign row becomes the bottleneck: keep a per-user counter row keyed on `(campaign_id, user_id)` and do a conditional increment (`… SET n = n + 1 WHERE n < limit`), so only the same user's redeems contend.
7. Move audit to an outbox table so events survive crashes.

## What breaks on 3 instances behind a load balancer

- **Each instance has its own in-memory H2 database.** Stock, vouchers and redemptions are per instance. A user can redeem their limit on each instance (2 × 3 = 6), the same voucher code can be redeemed once per instance, and stats depend on which instance answers. This is the main problem. Everything needs one shared database.
- **After moving to a shared database,** `schema.sql` plus `sql.init.mode: always` makes every instance that starts up drop and reseed the shared tables. A rolling deploy would wipe production data.
- **What does hold once the database is shared:** the per-user limit and the stock decrement. Both are protected by a database row lock, not by anything in the JVM.
- **Audit events** come from whichever instance handled the redeem and are lost if that instance dies before sending them. There are no retries.

## Reflection

I did this with a small team of Claude Code agents: an orchestrator agent that split up the work and reviewed it, and an engineer agent that wrote the code and tests. "The agent" below means that engineer agent.

- **What did you get wrong first, and how did you notice?**
  The first version of the limit was a plain "count the user's redemptions, then save" with no transaction. All the single-threaded tests passed, so it looked done. The agent didn't trust that for a redeem endpoint and added a test that fires 12 redeems at once for the same user against a limit of 2. All 12 succeeded, which showed the check and the write were interleaving across requests. Locking the campaign row inside a transaction brought it down to exactly 2. The orchestrator then re-ran the full suite (11/11) before signing it off.

- **Which AI suggestion did you reject, and why?**
  Early on, the orchestrator recommended that I write the code myself in a single session, so the AI log would be one raw transcript and I would know the change in detail. I never acted on it: the orchestrator had already handed the work to the engineer agent, and the feature was done before I answered. So it was less a decision than a default, and the cost is that the AI log is spread across several agent sessions.
  Inside the build, the agent also set aside two of its own options. Mocking the audit client in tests would start a second Spring context, which re-runs `schema.sql` and wipes the shared in-memory database under the other tests, so the tests create their own data instead. Fixing the race where two users redeem the same voucher at once is a real bug, but it doesn't break the per-user limit, so it is listed above instead of fixed.

- **What took you longest?**
  The concurrency work: writing the parallel test, confirming it failed, choosing where the lock should live, and then spotting that the lock created a new problem. The audit HTTP call has no timeout and was now running while the campaign row was locked, so one slow audit call would block every redeem in that campaign. Moving the call to after the commit fixed that. The other decision that needed thought was whether a voided redemption counts toward the limit. We decided it doesn't, because a void reads as a reversal, but that is still a product question.
