package tech.illusion.inkspace.book.layout

/**
 * 排版参数。全部用 px 表达而不是 sp/dp：`:book-core` 是纯 JVM 模块，不得依赖 Android 的
 * `Density`，dp→px 的换算由调用方（`:book-android`）在注入前完成。
 *
 * [fontFamilyId] 只是一个标识串，本模块不解析它——但它必须参与分页缓存的 key，
 * 否则换字体后行宽变了、旧页面却还留在缓存里。
 */
data class Typography(
    val fontSizePx: Float,
    val lineSpacingMultiplier: Float,
    val paragraphSpacingPx: Float,
    val fontFamilyId: String,
)

/** 可用于排版的正文区尺寸（px），已扣除页边距。 */
data class Viewport(val widthPx: Float, val heightPx: Float)
