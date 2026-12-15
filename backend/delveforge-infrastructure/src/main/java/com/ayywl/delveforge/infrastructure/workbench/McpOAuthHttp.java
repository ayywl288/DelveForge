package com.ayywl.delveforge.infrastructure.workbench;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpResponse.BodySubscribers;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.ayywl.delveforge.infrastructure.workbench.McpOAuthFailure.Reason;

import static com.ayywl.delveforge.infrastructure.workbench.McpOAuthFailure.incompatible;
import static com.ayywl.delveforge.infrastructure.workbench.McpOAuthFailure.network;

/** 限制元数据、注册和令牌响应的总耗时与正文尺寸，同时拒绝所有重定向。 */
final class McpOAuthHttp {
    private static final int MAX_BYTES = 64 * 1024;

    private final HttpClient client;
    private final Duration timeout;

    McpOAuthHttp(Duration timeout) {
        this.timeout = timeout;
        client = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    enum Stage {
        RESOURCE("资源元数据"), ISSUER("授权服务器元数据"), REGISTER("动态注册"), AUTHORIZE("授权跳转"), TOKEN("令牌交换或刷新");

        private final String label;

        Stage(String label) {
            this.label = label;
        }
    }

    HttpResponse<byte[]> send(Stage stage, HttpRequest.Builder request) {
        var status = new java.util.concurrent.atomic.AtomicInteger();
        var response = client.sendAsync(request.timeout(timeout).build(), headers -> {
            status.set(headers.statusCode());
            return new BoundedBody();
        });
        try {
            return response.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            response.cancel(true);
            Thread.currentThread().interrupt();
            throw network(stage.label + "阶段的 OAuth 请求已中断").at(stage, Reason.INTERRUPTED, status.get());
        } catch (TimeoutException timeout) {
            response.cancel(true);
            throw network(stage.label + "阶段的 OAuth 请求超时，请检查网络与远端服务").at(stage, Reason.TIMEOUT, status.get());
        } catch (ExecutionException failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof java.net.http.HttpTimeoutException) {
                    throw network(stage.label + "阶段的 OAuth 请求超时，请检查网络与远端服务").at(stage, Reason.TIMEOUT, status.get());
                }
                if (cause instanceof BodyTooLarge) {
                    throw incompatible("OAuth 服务响应超过 64 KiB").at(stage, Reason.TOO_LARGE, status.get());
                }
            }
            throw network(stage.label + "阶段的 OAuth 请求失败，请检查网络与远端服务").at(stage, Reason.TRANSPORT, status.get());
        }
    }

    private static final class BodyTooLarge extends IOException {}

    private static final class BoundedBody implements BodySubscriber<byte[]> {
        private final BodySubscriber<byte[]> body = BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private long received;

        @Override
        public CompletionStage<byte[]> getBody() {
            return body.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            body.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                received += buffer.remaining();
            }
            if (received > MAX_BYTES) {
                subscription.cancel();
                body.onError(new BodyTooLarge());
                return;
            }
            body.onNext(buffers);
        }

        @Override
        public void onError(Throwable failure) {
            body.onError(failure);
        }

        @Override
        public void onComplete() {
            body.onComplete();
        }
    }
}
