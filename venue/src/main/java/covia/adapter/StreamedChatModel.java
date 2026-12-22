package covia.adapter;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;

/**
 * A chat model whose reply is streamed from the provider and returned whole,
 * one call at a time (MODELS.md §5.3). While it waits it reports what has arrived, on
 * the calling thread and a few times a second at most, so the transport's
 * threads never wait on a listener. Interrupting the calling thread closes the
 * connection.
 *
 * <p>A reply is whole only when the provider says so: a stream that ends before
 * that fails the call with {@link CutShort}. A provider that answers with a plain
 * JSON document instead of a stream, as an endpoint that knows no streaming
 * does, is read by {@code documents}, the same provider's ordinary model, from
 * the answer already received. That model also asks, unstreamed, when the
 * provider refuses to stream but would answer.</p>
 */
final class StreamedChatModel implements ChatModel {

	/** How often what has arrived is reported, in milliseconds. */
	static final long REPORT_MS = 250;

	/** Told what a call has received so far. */
	@FunctionalInterface
	interface Watcher {
		/**
		 * @param text the reply's text so far, empty while there is none
		 * @param received bytes of response so far
		 */
		void received(String text, long received);
	}

	/** The provider's stream ended before its reply was complete. */
	static final class CutShort extends RuntimeException {
		private static final long serialVersionUID = 1L;
	}

	/** The provider reported a failure inside its stream: {@link #body} is the error as it sent it. */
	static final class StreamError extends RuntimeException {
		private static final long serialVersionUID = 1L;
		private final String body;

		StreamError(String body, Throwable cause) {
			super(cause);
			this.body = body;
		}

		String body() { return body; }
	}

	private final StreamingChatModel model;
	private final ChatModel documents;
	private final Supplier<ModelStream> calls;
	private Watcher watcher;

	/** @param calls starts a call on the transport both models use ({@link ModelHttpClientBuilder#newCall}) */
	StreamedChatModel(StreamingChatModel model, ChatModel documents, Supplier<ModelStream> calls) {
		this.model = model;
		this.documents = documents;
		this.calls = calls;
	}

	/** Reports what arrives to {@code watcher}. */
	StreamedChatModel watchedBy(Watcher watcher) {
		this.watcher = watcher;
		return this;
	}

	@Override public ChatRequestParameters defaultRequestParameters() { return model.defaultRequestParameters(); }
	@Override public Set<Capability> supportedCapabilities() { return model.supportedCapabilities(); }
	@Override public ModelProvider provider() { return model.provider(); }

	@Override
	public ChatResponse doChat(ChatRequest request) {
		ModelStream stream = calls.get();
		CompletableFuture<ChatResponse> reply = new CompletableFuture<>();
		StringBuffer text = new StringBuffer();
		// The end of the stream, after the model has seen it: an answer that is
		// still missing will not come.
		stream.onEnd(() -> {
			if (stream.whole() != null) reply.complete(null);
			else reply.completeExceptionally(unfinished(stream));
		});
		model.chat(request, new StreamingChatResponseHandler() {
			@Override public void onPartialResponse(String part) {
				text.append(part);
			}
			@Override public void onCompleteResponse(ChatResponse response) {
				if (stream.error() == null && isComplete(response, stream)) reply.complete(response);
				else reply.completeExceptionally(unfinished(stream));
			}
			@Override public void onError(Throwable e) {
				String error = stream.error();
				if (error != null) reply.completeExceptionally(new StreamError(error, e));
				// A model may fail on a stream without a single event: nothing was answered
				else if (stream.empty()) reply.completeExceptionally(new CutShort());
				// The provider refused before it ran anything, so asking unstreamed runs the request once
				else if (LangChainAdapter.refusesStreaming(e)) reply.complete(null);
				else reply.completeExceptionally(e);
			}
		});
		ChatResponse response;
		try {
			response = await(reply, text, stream);
		} finally {
			// Nothing after the reply, or after giving up on it, is wanted
			stream.cancel();
		}
		return (response != null) ? response : documents.chat(request);
	}

	/** Why a stream ended without a whole reply: the error the provider reported in it, if any. */
	private static RuntimeException unfinished(ModelStream stream) {
		return (stream.error() != null) ? new StreamError(stream.error(), null) : new CutShort();
	}

	/**
	 * A model that takes the end of the stream for the end of the reply, as
	 * OpenAI's format does, may be holding only part of it. The provider ended
	 * the reply if it gave a reason for stopping, or marked its last event.
	 */
	private boolean isComplete(ChatResponse response, ModelStream stream) {
		return !stream.closed() || stream.done() || response.finishReason() != null
			|| ProviderStop.of(response).providerValue != null;
	}

	private ChatResponse await(CompletableFuture<ChatResponse> reply, StringBuffer text, ModelStream stream) {
		Reported reported = new Reported(0, 0);
		try {
			while (true) {
				try {
					return reply.get(REPORT_MS, TimeUnit.MILLISECONDS);
				} catch (TimeoutException e) {
					reported = report(text, stream, reported);
				}
			}
		} catch (InterruptedException e) {
			report(text, stream, reported);
			Thread.currentThread().interrupt();
			throw new RuntimeException(e);
		} catch (ExecutionException e) {
			// What had arrived before the failure is all there will be of the reply
			report(text, stream, reported);
			if (e.getCause() instanceof RuntimeException failure) throw failure;
			throw new RuntimeException(e.getCause());
		}
	}

	/** What the watcher was last told. Bytes are counted before their text is read, so each may change alone. */
	private record Reported(long received, int characters) {}

	private Reported report(StringBuffer text, ModelStream stream, Reported last) {
		String soFar = text.toString();
		Reported now = new Reported(stream.received(), soFar.length());
		if (watcher != null && !now.equals(last)) watcher.received(soFar, now.received());
		return now;
	}
}
