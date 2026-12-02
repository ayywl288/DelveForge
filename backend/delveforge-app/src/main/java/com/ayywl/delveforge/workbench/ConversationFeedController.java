package com.ayywl.delveforge.workbench;

import com.ayywl.delveforge.application.workbench.WorkbenchRejection;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;

@RestController
@RequestMapping("/api/workbench/conversations")
final class ConversationFeedController {
    private static final String START = ConversationFeedController.class.getName() + ".start";
    private final ConversationFeed feed;
    private final WorkbenchStreams streams;

    ConversationFeedController(ConversationFeed feed, WorkbenchStreams streams) {
        this.feed = feed;
        this.streams = streams;
    }

    @ExceptionHandler(WorkbenchRejection.class)
    ResponseEntity<Map<String, String>> rejected(WorkbenchRejection failure) {
        return WorkbenchController.rejectionResponse(failure);
    }

    @GetMapping("/{id}")
    Map<String, Object> conversation(@PathVariable String id) {
        return feed.snapshot(feed.scope(id), false).fields();
    }

    @GetMapping(path = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter subscribe(@PathVariable String id, HttpServletRequest request, HttpServletResponse response) {
        var connection = streams.register(feed.scope(id));
        var emitter = new SseEmitter(Duration.ofMinutes(30).toMillis());
        response.setHeader("Cache-Control", "no-store");
        emitter.onCompletion(connection::close);
        emitter.onTimeout(connection::close);
        emitter.onError(error -> connection.close());
        request.setAttribute(START, (Runnable) () -> connection.start(feed, new WorkbenchStreams.Output() {
            @Override
            public void send(String event, Map<String, Object> fields) throws IOException {
                emitter.send(SseEmitter.event().name(event).data(fields, MediaType.APPLICATION_JSON));
            }

            @Override
            public void heartbeat() throws IOException {
                emitter.send(SseEmitter.event().comment("heartbeat"));
            }

            @Override
            public void complete() {
                emitter.complete();
            }
        }));
        request.setAttribute(WorkbenchStreams.Subscription.class.getName(), connection);
        return emitter;
    }

    /** MVC 初始化 emitter 后再写首帧，避免慢启动时框架缓存任意数量的 earlySendAttempts。 */
    @Configuration(proxyBeanMethods = false)
    static class AsyncStart implements WebMvcConfigurer, AsyncHandlerInterceptor {
        @Override
        public void addInterceptors(InterceptorRegistry registry) {
            registry.addInterceptor(this).addPathPatterns("/api/workbench/conversations/*/events");
        }

        @Override
        public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response,
                Object handler) {
            if (request.getAttribute(START) instanceof Runnable start) {
                request.removeAttribute(START);
                start.run();
            }
        }

        @Override
        public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                Object handler, Exception failure) {
            if (request.getAttribute(WorkbenchStreams.Subscription.class.getName())
                    instanceof WorkbenchStreams.Subscription subscription) {
                subscription.close();
            }
        }
    }
}
