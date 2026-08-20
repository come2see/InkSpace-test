package tech.illusion.inkspace

import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import tech.illusion.inkspace.ui.theme.InkTheme

/**
 * 应用入口。由 `SpatialApplication.onCreate` 的 `launch(::mainApp)` 调用。
 *
 * 窗口参数（id / form / 默认尺寸 / 磨砂背景 …）全在 `AndroidManifest.xml` 的
 * `.platform.LaunchActivity` 的 `pico.spatial.windowcontainer.*` meta-data 里，
 * 不在这里——[DefaultWindowContainer] 读的就是那些。
 *
 * [InkTheme] 而不是裸的 `PicoTheme`：它内部就包了 `PicoTheme`，额外提供正文区的"纸"配色
 * （见它的 KDoc）。
 */
fun mainApp(scope: SpatialAppScope) =
    with(scope) {
        DefaultWindowContainer {
            InkTheme {
                AppRoot()
            }
        }
    }
