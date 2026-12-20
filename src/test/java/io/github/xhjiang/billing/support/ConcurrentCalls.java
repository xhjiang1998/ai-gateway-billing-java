package io.github.xhjiang.billing.support;

import static io.github.xhjiang.billing.support.Checks.check;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntPredicate;

public final class ConcurrentCalls {
    private ConcurrentCalls() {}

    public static int race(int count, IntPredicate action) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CountDownLatch ready = new CountDownLatch(count), start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();
        try {
            for (int n = 0; n < count; n++) {
                int index = n;
                futures.add(
                        pool.submit(
                                () -> {
                                    ready.countDown();
                                    start.await();
                                    return action.test(index);
                                }));
            }
            check(ready.await(15, TimeUnit.SECONDS), "线程未就绪");
            start.countDown();
            int wins = 0;
            for (Future<Boolean> f : futures) if (f.get(45, TimeUnit.SECONDS)) wins++;
            return wins;
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }
}
