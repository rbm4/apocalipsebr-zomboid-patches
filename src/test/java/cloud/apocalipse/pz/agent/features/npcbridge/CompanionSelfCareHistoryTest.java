package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.agent.features.npcbridge.CompanionSelfCareHistory.Execution;
import cloud.apocalipse.pz.companion.SelfCareWire.Kind;
import cloud.apocalipse.pz.companion.SelfCareWire.Phase;
import cloud.apocalipse.pz.companion.SelfCareWire.Request;
import cloud.apocalipse.pz.companion.SelfCareWire.Result;
import cloud.apocalipse.pz.companion.SelfCareWire.Status;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("Companion self-care replay history")
class CompanionSelfCareHistoryTest {
    private static final long START_TIME = 100;
    private static final short ACTOR_ID = 42;
    private static final int ITEM_ID = -7;

    @Nested
    @DisplayName("Owner-thread replay transitions")
    class ReplayTransitions {
        @Test
        @DisplayName("Polls until the deadline and commits once")
        void testPollCommitsOnceAtDeadline() {
            // Preparing test:
            CompanionSelfCareHistory history = new CompanionSelfCareHistory();
            FakeExecution execution = new FakeExecution(10);

            // Calling original method:
            assertStatus(history.execute(request(1, Phase.START), START_TIME, ignored -> execution), Status.RUNNING);
            assertStatus(history.execute(request(1, Phase.POLL), START_TIME + 9, ignored -> null), Status.RUNNING);
            Assertions.assertEquals(0, execution.commitCalls(), "Execution should wait until its deadline");

            // Verifying behavior:
            Result completed = history.execute(request(1, Phase.POLL), START_TIME + 10, ignored -> null);
            assertStatus(completed, Status.COMPLETED);
            Assertions.assertSame(completed, history.execute(request(1, Phase.POLL), START_TIME + 11, ignored -> null),
                    "Terminal result should be replayed");
            Assertions.assertSame(completed, history.execute(request(1, Phase.START), START_TIME + 12, ignored -> null),
                    "Completed result should be returned for a repeated start");
            Assertions.assertSame(completed, history.execute(request(1, Phase.CANCEL), START_TIME + 13, ignored -> null),
                    "Completed result should be returned for a cancel");
            Assertions.assertEquals(1, execution.commitCalls(), "Execution should commit once");
        }

        @Test
        @DisplayName("Handles a deadline across the monotonic clock wrap")
        void testPollHandlesClockWraparound() {
            // Preparing test:
            CompanionSelfCareHistory history = new CompanionSelfCareHistory();
            FakeExecution execution = new FakeExecution(10);
            long started = Long.MAX_VALUE - 5;

            // Calling original method:
            assertStatus(history.execute(request(16, Phase.START), started, ignored -> execution),
                    Status.RUNNING);
            assertStatus(history.execute(request(16, Phase.POLL), Long.MAX_VALUE, ignored -> null), Status.RUNNING);
            assertStatus(history.execute(request(16, Phase.POLL), Long.MIN_VALUE + 3, ignored -> null), Status.RUNNING);
            assertStatus(history.execute(request(16, Phase.POLL), Long.MIN_VALUE + 4, ignored -> null),
                    Status.COMPLETED);

            // Verifying behavior:
            Assertions.assertEquals(1, execution.commitCalls(), "Wrapped deadline should commit once");
        }

        @Test
        @DisplayName("Does not reset a running operation on duplicate start")
        void testDuplicateStartDoesNotResetDeadline() {
            CompanionSelfCareHistory history = new CompanionSelfCareHistory();
            FakeExecution execution = new FakeExecution(10);
            AtomicInteger beginCalls = new AtomicInteger();
            assertStatus(history.execute(request(2, Phase.START), START_TIME, ignored -> {
                beginCalls.incrementAndGet();
                return execution;
            }), Status.RUNNING);

            assertStatus(history.execute(request(2, Phase.START), START_TIME + 5, ignored -> {
                beginCalls.incrementAndGet();
                return new FakeExecution(100);
            }), Status.RUNNING);
            Assertions.assertEquals(1, beginCalls.get(), "Duplicate start should not invoke begin again");
            assertStatus(history.execute(request(2, Phase.POLL), START_TIME + 10, ignored -> null), Status.COMPLETED);
            Assertions.assertEquals(1, execution.commitCalls(), "Original execution should commit at its deadline");
        }

        @Test
        @DisplayName("Fails an execution invalidated before its deadline")
        void testInvalidationFailsBeforeDeadline() {
            CompanionSelfCareHistory history = new CompanionSelfCareHistory();
            FakeExecution execution = new FakeExecution(100);
            assertStatus(history.execute(request(3, Phase.START), START_TIME, ignored -> execution), Status.RUNNING);
            execution.invalidate();

            Result failed = history.execute(request(3, Phase.POLL), START_TIME + 1, ignored -> null);
            assertStatus(failed, Status.FAILED);
            Assertions.assertSame(failed, history.execute(request(3, Phase.POLL), START_TIME + 2, ignored -> null),
                    "Invalidated operation should remain terminal");
            Assertions.assertEquals(0, execution.commitCalls(), "Invalid execution should not commit");
        }

        @Test
        @DisplayName("Cancels without committing")
        void testCancelDiscardsExecutionWithoutCommit() {
            CompanionSelfCareHistory history = new CompanionSelfCareHistory();
            FakeExecution execution = new FakeExecution(0);
            assertStatus(history.execute(request(4, Phase.START), START_TIME, ignored -> execution), Status.RUNNING);

            Result cancelled = history.execute(request(4, Phase.CANCEL), START_TIME + 1, ignored -> null);
            assertStatus(cancelled, Status.CANCELLED);
            Assertions.assertSame(cancelled, history.execute(request(4, Phase.POLL), START_TIME + 2, ignored -> null),
                    "Cancelled operation should remain terminal");
            Assertions.assertEquals(0, execution.commitCalls(), "Cancel should discard without committing");
        }

        @Test
        @DisplayName("Rejects unknown, stale, and conflicting requests without disturbing current work")
        void testStaleAndConflictingRequestsLeaveCurrentOperationAlone() {
            CompanionSelfCareHistory history = new CompanionSelfCareHistory();
            assertStatus(history.execute(request(10, Phase.POLL), START_TIME, ignored -> null), Status.FAILED);
            assertStatus(history.execute(request(11, Phase.CANCEL), START_TIME, ignored -> null), Status.FAILED);

            Request start = new Request(9, ACTOR_ID, Kind.BANDAGE, Phase.START, ITEM_ID, 3);
            FakeExecution execution = new FakeExecution(5);
            assertStatus(history.execute(start, START_TIME, ignored -> execution), Status.RUNNING);
            assertStatus(history.execute(new Request(8, ACTOR_ID, Kind.BANDAGE, Phase.START, ITEM_ID, 3),
                    START_TIME + 1, ignored -> null), Status.FAILED);
            assertStatus(history.execute(new Request(9, (short) (ACTOR_ID + 1), Kind.BANDAGE,
                    Phase.POLL, ITEM_ID, 3), START_TIME + 1, ignored -> null), Status.FAILED);
            assertStatus(history.execute(new Request(9, ACTOR_ID, Kind.DRINK, Phase.POLL,
                    ITEM_ID, -1), START_TIME + 1, ignored -> null), Status.FAILED);
            assertStatus(history.execute(new Request(9, ACTOR_ID, Kind.BANDAGE, Phase.POLL,
                    ITEM_ID - 1, 3), START_TIME + 1, ignored -> null), Status.FAILED);
            assertStatus(history.execute(new Request(9, ACTOR_ID, Kind.BANDAGE, Phase.POLL,
                    ITEM_ID, 4), START_TIME + 1, ignored -> null), Status.FAILED);
            assertStatus(history.execute(request(10, Phase.START), START_TIME + 1, ignored -> null), Status.FAILED);

            assertStatus(history.execute(new Request(9, ACTOR_ID, Kind.BANDAGE, Phase.POLL,
                    ITEM_ID, 3), START_TIME + 5, ignored -> null), Status.COMPLETED);
            assertStatus(history.execute(request(10, Phase.START), START_TIME + 6,
                    ignored -> new FakeExecution(0)), Status.RUNNING);
        }

        @Test
        @DisplayName("Fails closed for missing, invalid, or throwing begin operations")
        void testBeginFailureRemainsTerminal() {
            CompanionSelfCareHistory history = new CompanionSelfCareHistory();
            AtomicInteger beginCalls = new AtomicInteger();
            Result throwing = history.execute(request(12, Phase.START), START_TIME, ignored -> {
                beginCalls.incrementAndGet();
                throw new IllegalStateException("begin failed");
            });
            assertStatus(throwing, Status.FAILED);
            Assertions.assertSame(throwing, history.execute(request(12, Phase.POLL), START_TIME + 1, ignored -> {
                beginCalls.incrementAndGet();
                return new FakeExecution(0);
            }), "Begin exception should leave a terminal failed record");
            Assertions.assertEquals(1, beginCalls.get(), "Terminal replay should not call begin again");

            CompanionSelfCareHistory missing = new CompanionSelfCareHistory();
            assertStatus(missing.execute(request(13, Phase.START), START_TIME, ignored -> null), Status.FAILED);
            FakeExecution invalid = new FakeExecution(0);
            invalid.invalidate();
            CompanionSelfCareHistory invalidHistory = new CompanionSelfCareHistory();
            assertStatus(invalidHistory.execute(request(14, Phase.START), START_TIME, ignored -> invalid), Status.FAILED);
            Assertions.assertEquals(0, invalid.commitCalls(), "Invalid execution should not commit");
        }

        @Test
        @DisplayName("Stores failure before a throwing commit and never retries it")
        void testCommitExceptionFailsClosed() {
            CompanionSelfCareHistory history = new CompanionSelfCareHistory();
            FakeExecution execution = new FakeExecution(0);
            execution.throwOnCommit();

            assertStatus(history.execute(request(15, Phase.START), START_TIME, ignored -> execution), Status.RUNNING);
            Assertions.assertEquals(0, execution.commitCalls(), "Zero duration should not commit during start");
            Result failed = history.execute(request(15, Phase.POLL), START_TIME, ignored -> null);
            assertStatus(failed, Status.FAILED);
            Assertions.assertSame(failed, history.execute(request(15, Phase.POLL), START_TIME + 1, ignored -> null),
                    "Throwing commit should remain terminal");
            Assertions.assertEquals(1, execution.commitCalls(), "Throwing commit should not be retried");
        }
    }

    private static Request request(long operation, Phase phase) {
        return new Request(operation, ACTOR_ID, Kind.DRINK, phase, ITEM_ID, -1);
    }

    private static void assertStatus(Result result, Status expected) {
        Assertions.assertEquals(expected, result.status(), "Replay result status should match");
    }

    private static final class FakeExecution implements Execution {
        private final long durationNanos;
        private boolean valid = true;
        private boolean throwOnCommit;
        private int commitCalls;

        private FakeExecution(long durationNanos) {
            this.durationNanos = durationNanos;
        }

        @Override
        public long durationNanos() {
            return durationNanos;
        }

        @Override
        public boolean valid() {
            return valid;
        }

        @Override
        public boolean commit() {
            commitCalls++;
            if (throwOnCommit) throw new IllegalStateException("commit failed");
            return true;
        }

        private void invalidate() {
            valid = false;
        }

        private void throwOnCommit() {
            throwOnCommit = true;
        }

        private int commitCalls() {
            return commitCalls;
        }
    }
}
