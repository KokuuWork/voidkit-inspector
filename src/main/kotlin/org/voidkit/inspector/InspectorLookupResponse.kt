package org.voidkit.inspector

import com.google.gson.JsonElement
import com.google.gson.JsonSerializationContext
import com.google.gson.JsonSerializer
import com.google.gson.annotations.JsonAdapter
import org.voidkit.core.api.ApiJson
import java.lang.reflect.Type
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** ApiServer 在游戏线程调用 handler，在 HTTP 工作线程调用 Gson。仅在后者等待查询。 */
@JsonAdapter(InspectorLookupResponse.Serializer::class)
internal class InspectorLookupResponse(private val query: CompletableFuture<InspectorDb.QueryResult>) {
    private val submittingThread = Thread.currentThread()

    class Serializer : JsonSerializer<InspectorLookupResponse> {
        override fun serialize(src: InspectorLookupResponse, type: Type, context: JsonSerializationContext): JsonElement {
            if (Thread.currentThread() === src.submittingThread && !src.query.isDone) {
                return ApiJson.error("query_pending", "不能在提交线程等待查询")
            }
            val res = try {
                src.query.get(15, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                src.query.cancel(false)
                return ApiJson.error("query_timeout", "查询超时，请缩小范围")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return ApiJson.error("query_interrupted", "查询中断")
            } catch (_: java.util.concurrent.ExecutionException) {
                return ApiJson.error("query_failed", "查询失败")
            } catch (_: java.util.concurrent.CancellationException) {
                return ApiJson.error("query_cancelled", "查询已取消")
            }
            return ApiJson.obj(
                "ok", true,
                "nextCursor", res.nextCursor ?: -1L,
                "rows", res.rows.map { row ->
                    ApiJson.obj(
                        "id", row.id,
                        "time", row.time,
                        "world", row.world,
                        "x", row.x, "y", row.y, "z", row.z,
                        "actor", row.actor,
                        "action", row.action,
                        "material", row.material,
                        "amount", row.amount,
                        "source", row.source,
                        "hasNbt", row.nbt != null,
                    )
                },
            )
        }
    }
}
