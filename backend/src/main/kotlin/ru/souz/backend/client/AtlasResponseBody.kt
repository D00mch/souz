package ru.souz.backend.client

import java.io.IOException
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Flow
import okio.Buffer

/** Copy only accepted bytes so even tiny chunks cannot pin large HTTP receive buffers. */
internal class AtlasResponseBody(
    private val response: HttpResponse.ResponseInfo,
    private val limit: Int,
) : HttpResponse.BodySubscriber<ByteArray> {
    private val body = CompletableFuture<ByteArray>()
    private val bytes = Buffer()
    private lateinit var subscription: Flow.Subscription

    override fun getBody() = body

    override fun onSubscribe(subscription: Flow.Subscription) {
        this.subscription = subscription
        when {
            response.statusCode() != 200 -> {
                // Callers only use the status for failures, including revoked access.
                subscription.cancel()
                body.complete(ByteArray(0))
            }
            response.headers().firstValueAsLong("Content-Length").orElse(-1) > limit -> reject()
            else -> subscription.request(Long.MAX_VALUE)
        }
    }

    override fun onNext(items: List<ByteBuffer>) {
        if (body.isDone) return
        for (item in items) {
            if (bytes.size + item.remaining() > limit) return reject()
            bytes.write(item)
        }
    }

    private fun reject() {
        subscription.cancel()
        onError(IOException("Atlas response exceeds $limit bytes"))
    }

    override fun onError(error: Throwable) {
        bytes.clear()
        body.completeExceptionally(error)
    }

    override fun onComplete() {
        body.complete(bytes.readByteArray())
    }
}
