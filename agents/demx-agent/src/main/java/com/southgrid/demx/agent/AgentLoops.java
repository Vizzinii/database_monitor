package com.southgrid.demx.agent;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Agent 周期任务线程（W1.6）：心跳、配置拉取、上报、探针轮询、命令轮询各占一条独立 daemon 线程，
 * 任一循环内阻塞（HTTP/探针/命令执行）都不会拖住其它循环；{@link Loop#close()} 中断并等待线程退出。
 */
final class AgentLoops {
    private AgentLoops() {
    }

    static final class Loop implements AutoCloseable {
        private final String name;
        private final Thread thread;
        private final AtomicBoolean running = new AtomicBoolean(true);

        private Loop(String name, long intervalMs, Runnable task) {
            this.name = name;
            this.thread = new Thread(() -> {
                while (running.get() && !Thread.currentThread().isInterrupted()) {
                    long start = System.currentTimeMillis();
                    try {
                        task.run();
                    } catch (Throwable t) {
                        Log.error(name + " loop error", t);
                    }
                    long wait = intervalMs - (System.currentTimeMillis() - start);
                    if (wait > 0) {
                        try {
                            Thread.sleep(wait);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            }, name);
            this.thread.setDaemon(true);
        }

        Loop start() {
            thread.start();
            return this;
        }

        boolean isAlive() {
            return thread.isAlive();
        }

        @Override
        public void close() {
            running.set(false);
            thread.interrupt();
            try {
                thread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    static Loop start(String name, long intervalMs, Runnable task) {
        return new Loop(name, Math.max(10, intervalMs), task).start();
    }
}
