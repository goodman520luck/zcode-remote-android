package com.gslhz.zcoderemote;

import android.webkit.JavascriptInterface;

import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 事件镜像的接收端：JavascriptInterface 的回调线程必须立刻返回，
 * 所以这里只入队，由单个 worker 线程按顺序做「分片重组 → 交给解析器」（保序，
 * 且解析慢不阻塞页面）。队列按帧数（96）和总字符量（16MB）双重上限，过载丢最旧。
 *
 * 桥带 token 门禁（与 BlobBridge 同一机制）：token 只注入主框架，跨域 iframe
 * 拿不到，防止受信页面里的第三方 frame 伪造事件帧。
 */
final class EventBridge {
    private static final int MAX_QUEUE = 96;
    private static final long MAX_TOTAL_CHARS = 16L * 1024L * 1024L;

    private final LinkedBlockingDeque<String> queue = new LinkedBlockingDeque<>(MAX_QUEUE);
    private final AtomicLong totalChars = new AtomicLong();
    private final AtomicBoolean running = new AtomicBoolean();
    private final FrameReassembler reassembler = new FrameReassembler();
    private final Thread worker;
    private final EventParser parser;
    private volatile String bridgeToken;

    EventBridge(EventParser parser) {
        this.parser = parser;
        worker = new Thread(() -> {
            while (running.get()) {
                try {
                    String frame = queue.takeFirst();
                    totalChars.addAndGet(-frame.length());
                    try {
                        // 分片帧在此拼回完整信封；未拼齐的返回 null 直接跳过
                        String text = reassembler.feed(frame);
                        if (text != null) {
                            parser.feed(text);
                        }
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

    /** 每次向受信页面注入脚本前换新 token；桥只认持最新 token 的调用。 */
    synchronized String newToken() {
        bridgeToken = java.util.UUID.randomUUID().toString().replace("-", "");
        return bridgeToken;
    }

    @JavascriptInterface
    public void onFrame(String token, String frame) {
        if (frame == null || frame.isEmpty() || !running.get()) {
            return;
        }
        if (bridgeToken == null || !bridgeToken.equals(token)) {
            return;
        }
        totalChars.addAndGet(frame.length());
        while (!queue.offerLast(frame)) {
            // 帧数满：丢最旧再试
            String dropped = queue.pollFirst();
            if (dropped == null) {
                totalChars.addAndGet(-frame.length());
                return;
            }
            totalChars.addAndGet(-dropped.length());
        }
        while (totalChars.get() > MAX_TOTAL_CHARS) {
            // 总量超限（丢的可能就是刚入的这帧自己）：继续从头丢
            String dropped = queue.pollFirst();
            if (dropped == null) {
                totalChars.set(0); // 队列已空还有余量，纯属记账误差，归零
                return;
            }
            totalChars.addAndGet(-dropped.length());
        }
    }

    /** v1.1 只记录连接关闭；心跳健康巡检在后续版本使用。 */
    @JavascriptInterface
    public void onClosed(String code, String reason) {
    }
}
