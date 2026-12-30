# ArcContracts

ArcContracts is the standalone Paper plugin for RusCrafting's contracts and season gameplay. It owns contract gameplay while depending on ARC for host services and service registration.

The runtime and its Java API have independent immutable Maven coordinates:

- Runtime plugin: `ru.ruscrafting:ArcContracts` at `pluginVersion` in `gradle.properties`
- Java API: `ru.ruscrafting.arc:arc-contracts-api` at `contractsApiVersion` in the same file

ARC shades the API once. ArcContracts consumes it as `compileOnly`; add-ons should do the same and must not embed the API or shared provider implementations. Change `contractsApiVersion` before publishing a contract change. Runtime releases do not require an API version change.

## Finding and submitting resources

Online staff with `arccontracts.admin` and the local console can use
`/arc contracts admin` to check board availability, submission mode and the
number of submissions requiring review. Only the local console can use
`/arc contracts debug` to inspect aggregate journal, admission and refresh
state. A dash means that the value is unavailable. For a support number
such as `arc-<uuid>`, run `arc contracts debug <support-number>` in the
local console. This reads one cached submission. It reports the journal
phase, review reason, planned payout in minor units and whether a balance
change was confirmed. A missing cache entry or an unconfirmed payment
leaves the actual outcome unknown. Never infer that a second payout is safe.
Neither command starts recovery or queries Redis.

After RedisEconomy accepts a deposit, the gateway confirms the expected
balance remotely. An unavailable read can be retried twice within the same
five-second deadline. Only the read is repeated. Persistent ambiguity keeps
the reservation under review and records the provider status for diagnosis.

Contract repositories use the server name of the host Redis connection as
their local origin. Every server must have a unique name. Delayed local
notifications cannot replace a newer journal transition. Replicas continue
to receive the same entity messages from the leader.

The board, journal and weekly leaderboard need the shared Redis service.
Only submissions on the enforcing leader require RedisEconomy. The console
field `redis_economy` reports the binding checked at startup or reload
(`ready`, `plugin_unavailable`, `api_unavailable` or `api_incompatible`).
Disabling RedisEconomy immediately blocks new submissions, including quotes
from open forms, before inventory removal. Reads remain available. Restoring
payments requires a successful ArcContracts reload or restart with RedisEconomy enabled.

`/arc contracts inventory` groups eligible stacks by buyer, with the amount
each buyer can accept and an estimated payout. The main menu and the board
inside the auction hall open the same view. The optional personal trail can
follow a normal /spawn trip from Survival. Its short-lived Redis hint grants no
access to goods or payment. The live NPC click is still required.

At the desk, Shift-click or use **Положить всё подходящее** to stage items in
the right-hand slots. Bulk fill skips golden food, netherite ingots and scraps.
Move those stacks explicitly to sell them. On multi-page desks, the first page
gives priority to items in the player's bag at opening time. Any page accepts
the full assortment. A player-initiated close offers exactly the staged items.
The paper receipt allows immediate submission without closing the window.
**Забрать всё**, plugin-driven changes, disconnects and expired access return
the goods. Overflow stays in the player's saved desk for withdrawal only.
Each batch is quoted again on the leader and committed through the existing
escrow coordinator. Prices and quotas can change while the desk is open.

`/arc contracts hand` searches the current book for the main-hand item,
including both species-specific and general raw fish orders. Browsing shows
the buyer and personal unit price. It never grants access to a desk. At
Mateo (NPC 439), right-click for food procurement or sneak and right-click
for an ArcOrigin waiter shift. At Makar (NPC 465), **Сдать материалы** in the
machine shop opens the furniture desk. Its three family orders accept mixed
logs and stems, mixed planks and mixed wool colours. Each has its own quota.
String and leather have separate orders. A replacement NPC needs a fresh click,
even when it reuses the same Citizens ID and location.

On the enforcing Spawn leader, each visible Citizens buyer can show a speech
bubble. Mila's bubble turns horizontally with each visitor's camera. The frame,
tail, caption and item stay together as visitors walk around her, keeping each
visitor's place in the conversation. The other buyers face the visitor's
horizontal position on first sight and keep that heading through later lines
and head turns. Visitors on opposite sides have independent views. Personal greetings alternate with
requests for one item at a time. The item model completes the sentence.
A matching main-hand item lights up the tracked buyer for that viewer only.
ARC supplies `arc-origin-api` 0.1.5 and owns the shared highlight service.
Animated actors bind that highlight to the visible figure. A selected route
takes priority over incidental matches in the viewer's hand.
Changing slots, swapping hands or replacing the selected stack schedules
one check on the next tick. A single item can identify the buyer even when
the minimum batch is larger. The outline neither reserves stock nor authorizes
a submission. The normal click, quota, price and inventory checks still apply.

The display uses the last validated local view. It excludes closed or
unaffordable orders and applies pending reservations and personal limits.
Speech changes every three seconds. The viewing range is 24 blocks. At a fixed
sheet, passing the edge hides the old face before a new visit can start from that side.
A brief aside can omit the item while the outline
stays on. The feature needs both Citizens and PacketEvents. An unavailable
model cannot block other orders or affect the submission path.

In the local console, `/arc contracts debug` reports `bubbles` and the last
one-second pass. `bubble_desks` counts desks, `bubble_groups` groups
recipients by sheet and the item shown or no item, and `bubble_icons`
counts distinct models per sheet. Mila shares one sheet across all viewing
angles. `bubble_viewers` counts visitors with
an accepted page. The client can still cull a page after admission.
`desk_outlines` counts viewer and buyer pairs.
None of these counters confirms that a client rendered the effect.

Mateo's `arc:custom_harvest` accepts registered ItemsAdder produce at all
three quality levels and golden tomatoes. `arc:custom_catch` accepts the
16 ArcFishing species caught on Spawn. Mateo checks the species, original
name, model, size and Spawn mark, including the original data on older catches.
Survival trophies and decorations do not qualify. Each group uses one price
and quota, separate from vanilla apples and cod. If ItemsAdder is missing,
produce can be returned but cannot be sold.
Since 0.1.57, Mateo no longer buys dishes or ingredients from
`food_and_produce`. Orders for `arc:prepared_food` and `arc:produce` disappear
from the current board without redrawing the saved week. Their allocated
budgets, payments, reservations and original item snapshots remain available
for accounting and recovery. No other order inherits their slots.

An explicit group count covering the whole catalog lets the leader extend an
existing week. A higher configured weekly ceiling can fund those additions.
Saved definitions, payments and holds remain in place. The ceiling is shared
by all players. Each player also has an item limit per order. Before publishing
a plan with more than 64 orders or an increased ceiling, upgrade every reader
to 0.1.53 or later and verify the configured ceiling there. The catalog limit
is 128 orders total and 64 per selected group. Older readers cannot consume the
expanded plan, including during rollback. Keep the compatible readers and
ceiling for the lifetime of the plan and its history.

If a sale cannot be confirmed, the player can click the chat receipt to copy
the submission ID. Use that ID to check the logs and submission journal before
reconciliation. An ID alone does not establish that items or money moved.

## Build and verification

Use JDK 25. Unit tests use the shared Paper test kit. Redis integration tests run against disposable services and require Docker. CI also builds separate Citizens test and crash-recovery fixture plugins; these fixtures are not part of the production JAR. `fixtureVersion` versions their immutable artifacts independently of `pluginVersion` and `contractsApiVersion`.

For the Paper 26.3 classpath, set `PAPER_TEST_INIT` to
`.github/actions/paper-tests/paper263.init.gradle` from the arc-core commit
pinned in [CI](.github/workflows/ci.yml). CI also runs
`./gradlew --init-script "$PAPER_TEST_INIT" integrationTest` on a disposable runner.

```bash
./gradlew --init-script "$PAPER_TEST_INIT" test
./gradlew shadowJar contractTestFixtureJar contractCrashFixtureJar
./scripts/verify-shadow-jar.sh
./scripts/verify-contract-fixtures.sh
```

CI runs the pinned `arc-core` consumer verifier, unit and integration tests, deterministic packaging, and JAR ownership checks. A green push to `main` publishes the runtime JAR/POM, both test-fixture JARs/POMs, and API JAR, sources JAR, POM, and Gradle module metadata to the RusCrafting Maven repository. The publisher checks all immutable coordinates before upload and verifies public readback. There is no GitHub Release step.

If only the Maven upload or readback times out, rerun the failed `publish`
job. For seven days it can reuse the exact archive from the successful
verification job. The download checks its digest. An expired archive
requires a new build.

## Metrics

ArcContracts requests a 2048-handle metrics scope from `ArcMetricsService`;
the shared default remains 128. The largest snapshot allowed by the current
configuration is 1202 handles: 64 resource views × 12, 16 stages × (2 cash +
1 status), 64 season resource links × 2, 16 bound rewards × 2, 16 dungeon
contracts × 2 money gauges, 29 season-journal gauges, 19 submission-journal
gauges, 1 + 16 × 8 dungeon-observation gauges, 2 season-window gauges, and 15
global policy/state/availability/budget gauges. The remaining 846 handles are
fixed headroom. Reload discards snapshots still being calculated by the retired
scope. Unchanged metric keys reuse their handles, while a changed key set closes and
reopens the scope so old status and removed-contract series are removed.
If an observe replica temporarily combines catalogs beyond the scope budget,
it submits the points in the same order without caching their keys. The next
snapshot replaces that scope, including when the replica returns to normal.

For composite development, set `arcCoreDir` to a local `arc-core` checkout.
CI resolves the immutable release pinned in `arc-core-consumer.toml`.
