package org.feeluown.mobile

/**
 * 来源能力声明注册表。
 *
 * 未注册来源一律返回保守声明（可搜索、可返回元数据，但不可播放、不可提供完整曲目），
 * 避免把未经核实的来源误判为可播放；注册只改变本进程内的能力视图，不修改用户的
 * Provider 启用状态与设置迁移数据。
 */
class SourceCapabilityRegistry(
    declarations: List<SourceCapabilityDeclaration> = emptyList(),
) {
    private val declarations = declarations.associateBy { it.providerId }.toMutableMap()

    fun register(declaration: SourceCapabilityDeclaration) {
        declarations[declaration.providerId] = declaration
    }

    fun registerAll(items: List<SourceCapabilityDeclaration>) {
        items.forEach(::register)
    }

    /** 仅返回显式注册过的声明；未注册返回 null，调用方需自行决定是否保守处理。 */
    fun registered(providerId: String): SourceCapabilityDeclaration? = declarations[providerId]

    /** 返回可用于搜索合并/播放路由的声明；未注册时使用保守默认。 */
    fun resolve(providerId: String): SourceCapabilityDeclaration =
        declarations[providerId] ?: conservativeDeclaration(providerId)

    fun snapshot(): List<SourceCapabilityDeclaration> = declarations.values.sortedBy { it.providerId }

    companion object {
        fun conservativeDeclaration(providerId: String): SourceCapabilityDeclaration =
            SourceCapabilityDeclaration(
                providerId = providerId,
                canSearch = true,
                canProvideMetadata = true,
                canResolvePlayback = false,
                canProvideFullTrack = false,
                canProvideHighQuality = false,
                canProvideLicenseInfo = false,
                canDownload = false,
                healthStatus = SourceHealthStatus.UNKNOWN,
            )
    }
}
