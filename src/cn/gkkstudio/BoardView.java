package cn.gkkstudio;

import javax.swing.JComponent;
import java.nio.file.Path;
import java.util.List;

/**
 * 板块视图的公共接口：主窗口只认这几个方法，音频 / 视频 / 图片 / 扒谱都是它。
 */
interface BoardView {

    /** 往队列里加文件。 */
    void addPaths(List<Path> paths);

    /** 正在处理中？ */
    boolean isRunning();

    /** 显卡开关（只有视频板块真正用得上，其他板块忽略）。 */
    void setUseGpu(boolean useGpu);

    /** 关窗口时收尾（停子进程、关引擎）。 */
    void close();

    /** 作为卡片加到 CardLayout 里。 */
    JComponent component();

    /** 这个板块当前的输出目录（侧栏「打开输出文件夹」用）；没有就返回 null。 */
    default Path outputDirectory() {
        return null;
    }
}
