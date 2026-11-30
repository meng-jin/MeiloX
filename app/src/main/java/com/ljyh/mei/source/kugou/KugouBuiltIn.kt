package com.ljyh.mei.source.kugou

import android.content.Context
import com.ljyh.mei.source.core.ProviderRegistry
import dev.lanmusic.app.embedded.ApiVariant

/** 把两种平台的内置酷狗音源注册进 MeiloX 的统一 provider 表。 */
object KugouBuiltIn {
    @Volatile private var installed = false

    @Synchronized
    fun install(context: Context, registry: ProviderRegistry) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        for (variant in ApiVariant.entries) {
            val provider = KugouProvider(app, variant)
            if (registry.instance(provider.instanceId) == null) registry.register(provider)
        }
    }
}
