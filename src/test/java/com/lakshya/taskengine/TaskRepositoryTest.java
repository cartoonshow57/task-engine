package com.lakshya.taskengine;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.lakshya.taskengine.common.Task;
import com.lakshya.taskengine.common.TaskRepository;
import com.lakshya.taskengine.common.TaskStatus;
import java.time.OffsetDateTime;
import com.lakshya.taskengine.common.TaskRepository.InsertResult;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "taskengine.scheduling.enabled=false")
class TaskRepositoryTest {

    @Autowired
    TaskRepository repository;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void cleanTable() {
        jdbc.sql("DELETE FROM tasks").update();
    }

    @Test
    void newTaskIsPendingWithDefaults() {
        long id = repository.insert("send-email", "{\"to\":\"a@example.com\"}", 3);

        Task task = repository.findById(id).orElseThrow();

        assertThat(task.type()).isEqualTo("send-email");
        assertThat(task.status()).isEqualTo(TaskStatus.PENDING);
        assertThat(task.attempts()).isZero();
        assertThat(task.maxAttempts()).isEqualTo(3);
        assertThat(task.lockedBy()).isNull();
    }

    @Test
    void claimNextMarksTheTaskRunningForThatWorker() {
        long id = repository.insert("send-email", "{}", 3);

        Task claimed = repository.claimNext("worker-1", 30).orElseThrow();

        assertThat(claimed.id()).isEqualTo(id);
        assertThat(claimed.status()).isEqualTo(TaskStatus.RUNNING);
        assertThat(claimed.attempts()).isEqualTo(1);
        assertThat(claimed.lockedBy()).isEqualTo("worker-1");
        assertThat(claimed.leaseExpiresAt()).isNotNull();
    }

    @Test
    void claimNextReturnsNothingWhenNoTaskIsDue() {
        assertThat(repository.claimNext("worker-1", 30)).isEmpty();
    }

    @Test
    void markSucceededFinishesTheTask() {
        long id = repository.insert("send-email", "{}", 3);
        repository.claimNext("worker-1", 30);

        boolean recorded = repository.markSucceeded(id, "worker-1");

        assertThat(recorded).isTrue();
        Task task = repository.findById(id).orElseThrow();
        assertThat(task.status()).isEqualTo(TaskStatus.SUCCEEDED);
        assertThat(task.lockedBy()).isNull();
    }

    @Test
    void anotherWorkerCannotFinishYourTask() {
        long id = repository.insert("send-email", "{}", 3);
        repository.claimNext("worker-1", 30);

        boolean recorded = repository.markSucceeded(id, "worker-2");

        assertThat(recorded).isFalse();
        Task task = repository.findById(id).orElseThrow();
        assertThat(task.status()).isEqualTo(TaskStatus.RUNNING);
        assertThat(task.lockedBy()).isEqualTo("worker-1");
    }

    @Test
    void manyWorkersNeverClaimTheSameTask() throws Exception {
        int taskCount = 200;
        int workerCount = 8;
        for (int i = 0; i < taskCount; i++) {
            repository.insert("send-email", "{}", 3);
        }

        ExecutorService pool = Executors.newFixedThreadPool(workerCount);
        CountDownLatch startingGun = new CountDownLatch(1);
        List<Future<List<Long>>> results = new ArrayList<>();

        for (int w = 1; w <= workerCount; w++) {
            String workerId = "worker-" + w;
            results.add(pool.submit(() -> {
                startingGun.await();
                List<Long> mine = new ArrayList<>();
                Optional<Task> next;
                while ((next = repository.claimNext(workerId, 30)).isPresent()) {
                    mine.add(next.get().id());
                }
                return mine;
            }));
        }

        startingGun.countDown();

        List<Long> allClaimed = new ArrayList<>();
        for (Future<List<Long>> result : results) {
            allClaimed.addAll(result.get(30, TimeUnit.SECONDS));
        }
        pool.shutdown();

        assertThat(allClaimed).hasSize(taskCount);
        assertThat(allClaimed).doesNotHaveDuplicates();
    }

    @Test
    void expiredLeaseReturnsTheTaskToPending() {
        long id = repository.insert("send-email", "{}", 3);
        repository.claimNext("worker-1", -1); // a lease that is already over

        int recovered = repository.recoverExpiredTasks();

        assertThat(recovered).isEqualTo(1);
        Task task = repository.findById(id).orElseThrow();
        assertThat(task.status()).isEqualTo(TaskStatus.PENDING);
        assertThat(task.lockedBy()).isNull();
        assertThat(task.attempts()).isEqualTo(1);
    }

    @Test
    void aTaskWithNoAttemptsLeftBecomesDeadWhenItsLeaseExpires() {
        long id = repository.insert("send-email", "{}", 1);
        repository.claimNext("worker-1", -1); // attempts is now 1 of 1

        repository.recoverExpiredTasks();

        Task task = repository.findById(id).orElseThrow();
        assertThat(task.status()).isEqualTo(TaskStatus.DEAD);
        assertThat(task.lastError()).contains("Lease expired");
    }

    @Test
    void aTaskWithAValidLeaseIsLeftAlone() {
        long id = repository.insert("send-email", "{}", 3);
        repository.claimNext("worker-1", 30);

        int recovered = repository.recoverExpiredTasks();

        assertThat(recovered).isZero();
        assertThat(repository.findById(id).orElseThrow().status()).isEqualTo(TaskStatus.RUNNING);
    }

    @Test
    void onlyTheOwnerCanExtendALease() {
        long id = repository.insert("send-email", "{}", 3);
        repository.claimNext("worker-1", 30);

        assertThat(repository.extendLease(id, "worker-1", 30)).isTrue();
        assertThat(repository.extendLease(id, "worker-2", 30)).isFalse();
    }

    @Test
    void aHeartbeatSavesTheTaskFromRecovery() {
        long id = repository.insert("send-email", "{}", 3);
        repository.claimNext("worker-1", -1); // the lease has already run out
        repository.extendLease(id, "worker-1", 30); // but the worker is alive and says so

        assertThat(repository.recoverExpiredTasks()).isZero();
        assertThat(repository.findById(id).orElseThrow().status()).isEqualTo(TaskStatus.RUNNING);
    }

    @Test
    void aFailedTaskGoesBackToPendingWithALaterRunTime() {
        long id = repository.insert("send-email", "{}", 3);
        repository.claimNext("worker-1", 30);

        boolean recorded = repository.markFailed(id, "worker-1", "boom");

        assertThat(recorded).isTrue();
        Task task = repository.findById(id).orElseThrow();
        assertThat(task.status()).isEqualTo(TaskStatus.PENDING);
        assertThat(task.attempts()).isEqualTo(1);
        assertThat(task.lastError()).isEqualTo("boom");
        assertThat(task.lockedBy()).isNull();
        assertThat(task.runAt()).isAfter(OffsetDateTime.now());
    }

    @Test
    void aFailedTaskWaitsForItsRetryTimeBeforeBeingClaimedAgain() {
        long id = repository.insert("send-email", "{}", 3);
        repository.claimNext("worker-1", 30);
        repository.markFailed(id, "worker-1", "boom"); // retry is due in about 2 seconds

        assertThat(repository.claimNext("worker-2", 30)).isEmpty();
    }

    @Test
    void aTaskBecomesDeadAfterItsLastFailedAttempt() {
        long id = repository.insert("send-email", "{}", 1);
        repository.claimNext("worker-1", 30); // attempt 1 of 1

        repository.markFailed(id, "worker-1", "boom");

        Task task = repository.findById(id).orElseThrow();
        assertThat(task.status()).isEqualTo(TaskStatus.DEAD);
        assertThat(task.lastError()).isEqualTo("boom");
    }

    @Test
    void anotherWorkerCannotRecordYourFailure() {
        long id = repository.insert("send-email", "{}", 3);
        repository.claimNext("worker-1", 30);

        boolean recorded = repository.markFailed(id, "worker-2", "boom");

        assertThat(recorded).isFalse();
        assertThat(repository.findById(id).orElseThrow().status()).isEqualTo(TaskStatus.RUNNING);
    }

    @Test
    void countByStatusCountsEachStatus() {
        repository.insert("a", "{}", 3);
        repository.insert("b", "{}", 3);
        repository.insert("c", "{}", 3);
        long first = repository.claimNext("worker-1", 30).orElseThrow().id();
        repository.markSucceeded(first, "worker-1");
        repository.claimNext("worker-1", 30); // a second task is now running

        Map<TaskStatus, Long> counts = repository.countByStatus();

        assertThat(counts)
                .containsEntry(TaskStatus.PENDING, 1L)
                .containsEntry(TaskStatus.RUNNING, 1L)
                .containsEntry(TaskStatus.SUCCEEDED, 1L)
                .doesNotContainKey(TaskStatus.DEAD);
    }

    @Test
    void countByStatusIsEmptyWhenThereAreNoTasks() {
        assertThat(repository.countByStatus()).isEmpty();
    }

    @Test
    void sameKeyTwiceCreatesOnlyOneTask() {
        InsertResult first = repository.insert("send-email", "{}", 3, "key-1");
        InsertResult second = repository.insert("send-email", "{}", 3, "key-1");

        assertThat(first.created()).isTrue();
        assertThat(second.created()).isFalse();
        assertThat(second.id()).isEqualTo(first.id());
        assertThat(repository.countByStatus()).containsEntry(TaskStatus.PENDING, 1L);
    }

    @Test
    void differentKeysCreateDifferentTasks() {
        InsertResult a = repository.insert("send-email", "{}", 3, "key-a");
        InsertResult b = repository.insert("send-email", "{}", 3, "key-b");

        assertThat(a.created()).isTrue();
        assertThat(b.created()).isTrue();
        assertThat(a.id()).isNotEqualTo(b.id());
    }

    @Test
    void tasksWithoutAKeyAreAlwaysCreated() {
        InsertResult a = repository.insert("send-email", "{}", 3, null);
        InsertResult b = repository.insert("send-email", "{}", 3, null);

        assertThat(a.created()).isTrue();
        assertThat(b.created()).isTrue();
        assertThat(a.id()).isNotEqualTo(b.id());
    }

    @Test
    void matchesRequestComparesTypePayloadAndAttempts() {
        long id = repository.insert("send-email", "{\"to\":\"a@example.com\",\"x\":1}", 3);

        // the same payload with different spacing and key order still matches
        assertThat(repository.matchesRequest(id, "send-email", "{\"x\": 1, \"to\": \"a@example.com\"}", 3)).isTrue();
        assertThat(repository.matchesRequest(id, "send-sms", "{\"to\":\"a@example.com\",\"x\":1}", 3)).isFalse();
        assertThat(repository.matchesRequest(id, "send-email", "{}", 3)).isFalse();
        assertThat(repository.matchesRequest(id, "send-email", "{\"to\":\"a@example.com\",\"x\":1}", 5)).isFalse();
    }

    @Test
    void manyIdenticalRequestsAtTheSameInstantCreateOneTask() throws Exception {
        int requests = 16;
        ExecutorService pool = Executors.newFixedThreadPool(requests);
        CountDownLatch startingGun = new CountDownLatch(1);
        List<Future<InsertResult>> futures = new ArrayList<>();

        for (int i = 0; i < requests; i++) {
            futures.add(pool.submit(() -> {
                startingGun.await();
                return repository.insert("send-email", "{}", 3, "same-key");
            }));
        }

        startingGun.countDown();

        List<InsertResult> results = new ArrayList<>();
        for (Future<InsertResult> future : futures) {
            results.add(future.get(30, TimeUnit.SECONDS));
        }
        pool.shutdown();

        assertThat(results).filteredOn(InsertResult::created).hasSize(1);
        assertThat(results).extracting(InsertResult::id).containsOnly(results.get(0).id());
        assertThat(repository.countByStatus()).containsEntry(TaskStatus.PENDING, 1L);
    }

    @Test
    void aDelayedTaskIsNotClaimedUntilItIsDue() {
        long id = repository.insert("send-email", "{}", 3, 60, null).id();

        assertThat(repository.claimNext("worker-1", 30)).isEmpty();

        Task task = repository.findById(id).orElseThrow();
        assertThat(task.status()).isEqualTo(TaskStatus.PENDING);
        assertThat(task.runAt()).isAfter(OffsetDateTime.now().plusSeconds(50));
    }

    @Test
    void aTaskWithNoDelayIsDueAtOnce() {
        long id = repository.insert("send-email", "{}", 3, 0, null).id();

        assertThat(repository.claimNext("worker-1", 30).orElseThrow().id()).isEqualTo(id);
    }

    @Test
    void aDelayedTaskDoesNotBlockTheTasksBehindIt() {
        repository.insert("later", "{}", 3, 60, null);
        long soon = repository.insert("now", "{}", 3, 0, null).id();

        assertThat(repository.claimNext("worker-1", 30).orElseThrow().id()).isEqualTo(soon);
    }

    @Test
    void aHigherPriorityTaskIsClaimedFirst() {
        repository.insert("bulk", "{}", 3, 0, 1, null);
        long urgent = repository.insert("urgent", "{}", 3, 0, 9, null).id();

        assertThat(repository.claimNext("worker-1", 30).orElseThrow().id()).isEqualTo(urgent);
    }

    @Test
    void tasksOfTheSamePriorityRunOldestFirst() {
        long first = repository.insert("a", "{}", 3, 0, 5, null).id();
        repository.insert("b", "{}", 3, 0, 5, null);

        assertThat(repository.claimNext("worker-1", 30).orElseThrow().id()).isEqualTo(first);
    }

    @Test
    void anUrgentTaskThatIsNotDueYetDoesNotBlockDueTasks() {
        repository.insert("urgent-later", "{}", 3, 60, 9, null);
        long normal = repository.insert("normal-now", "{}", 3, 0, 5, null).id();

        assertThat(repository.claimNext("worker-1", 30).orElseThrow().id()).isEqualTo(normal);
    }

    @Test
    void aTaskWithoutAPriorityGetsTheDefault() {
        long id = repository.insert("send-email", "{}", 3);

        assertThat(repository.findById(id).orElseThrow().priority()).isEqualTo(TaskRepository.DEFAULT_PRIORITY);
    }

    @Test
    void thePriorityIsSavedWithTheTask() {
        long id = repository.insert("send-email", "{}", 3, 0, 8, null).id();

        assertThat(repository.findById(id).orElseThrow().priority()).isEqualTo(8);
    }

    @Test
    void aRetriedTaskKeepsItsPriority() {
        long id = repository.insert("send-email", "{}", 3, 0, 9, null).id();
        repository.claimNext("worker-1", 30);
        repository.markFailed(id, "worker-1", "boom");

        assertThat(repository.findById(id).orElseThrow().priority()).isEqualTo(9);
    }

    @Test
    void aReusedKeyWithADifferentPriorityDoesNotMatch() {
        long id = repository.insert("send-email", "{}", 3, 0, 9, "key-1").id();

        assertThat(repository.matchesRequest(id, "send-email", "{}", 3, 9)).isTrue();
        assertThat(repository.matchesRequest(id, "send-email", "{}", 3, 5)).isFalse();
    }
}