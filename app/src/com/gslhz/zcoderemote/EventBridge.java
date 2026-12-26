package com.gslhz.zcoderemote;

import android.webkit.JavascriptInterface;

import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 事件镜像的接收端：JavascriptInterface 的回调线程必须立刻返回，
 * 所以这里只入队，由单个 worker 线程按顺序交给解析器（保序，且解析慢不阻塞页面）。
 * 队列有硬上限，过载丢最旧——新事件比旧事件重要。
 */
final class EventBridge {
    private static final int MAX_QUEUE = 96;
    private static final long MAX_TOTAL_CHARS = 16L * 1024L * 1024L;

    private final LinkedBlockingDeque<String> queue = new LinkedBlockingDeque<>(MAX_QUEUE);
    private final AtomicLong totalChars = new AtomicLong();
    private final AtomicBoolean running = new AtomicBoolean();
    private final Thread worker;
    private final EventParser parser;

    EventBridge(EventParser parser) {
        this.parser = parser;
        worker = new Thread(() -> {
            while (running.get()) {
                try {
                    String frame = queue.takeFirst();
                    totalChars.addAndGet(-frame.length());
                    try {
                        parser.feed(frame);
                    } catch (RuntimeException ignored) {
                        // 单帧解析失败不能带走 worker
                    }
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "zcoderemote-event-worker");
        worker.setDaemon(true);
    }

    void start() {
        if (running.compareAndSet(false, true)) {
            worker.start();
        }
    }

    void stop() {
        if (running.compareAndSet(true, false)) {
            worker.interrupt();
        }
    }

    @JavascriptInterface
    public void onFrame(String frame) {
        if (frame == null || frame.isEmpty() || !running.get()) {
            return;
        }
        totalChars.addAndGet(frame.length());
        while (!queue.offerLast(frame)) {
            // 队列满：丢最旧再试
            String dropped = queue.pollFirst();
            if (dropped == null) {
                break;
            }
            totalChars.addAndGet(-dropped.length());
        }
    }

    /** v1.1 只记录连接关闭；心跳健康巡检在后续版本使用。 */
    @JavascriptInterface
    public void onClosed(String code, String reason) {
    }
}
