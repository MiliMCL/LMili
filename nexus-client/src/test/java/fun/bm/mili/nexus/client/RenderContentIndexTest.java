package fun.bm.mili.nexus.client;

import fun.bm.mili.nexus.render.RenderMessages;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 客户端内容身份索引回归测试 —— 直接守护「渲染类 mod（jera/玉）不再误判自定义物品」
 * 的查询入口：kindOf / isCustomItem 只回答服务端权威声明，不猜测。
 */
class RenderContentIndexTest {

    private final RenderContentIndex index = RenderContentIndex.getInstance();

    @BeforeEach
    void setUp() {
        this.index.clear();
    }

    @AfterEach
    void tearDown() {
        this.index.clear();
    }

    @Test
    void applyDeltaReplacesWholeTableAndTracksRevision() {
        assertEquals(2, this.index.applyDelta(new RenderMessages.RegistryDelta(4, List.of(
                new RenderMessages.ContentEntry((byte) 0, "ce:bellflower", "Bellflower"),
                new RenderMessages.ContentEntry((byte) 1, "ce:rice_ball", "Rice Ball")))));
        assertEquals(4, this.index.revision());
        assertEquals(2, this.index.size());

        // 全量语义：第二次快照只保留自己声明的条目
        assertEquals(1, this.index.applyDelta(new RenderMessages.RegistryDelta(5, List.of(
                new RenderMessages.ContentEntry((byte) 2, "ce:altar", "Altar")))));
        assertEquals(5, this.index.revision());
        assertEquals(1, this.index.size());
        assertFalse(this.index.contains("ce:rice_ball"));
        assertTrue(this.index.contains("ce:altar"));
    }

    @Test
    void kindLookupUsesAuthoritativeKindNames() {
        this.index.applyDelta(new RenderMessages.RegistryDelta(1, List.of(
                new RenderMessages.ContentEntry((byte) 0, "ce:bellflower", ""),
                new RenderMessages.ContentEntry((byte) 1, "ce:rice_ball", ""),
                new RenderMessages.ContentEntry((byte) 2, "ce:altar", ""))));

        assertEquals(Optional.of("BLOCK"), this.index.kindOf("ce:bellflower"));
        assertEquals(Optional.of("ITEM"), this.index.kindOf("ce:rice_ball"));
        assertEquals(Optional.of("BLOCK_ENTITY"), this.index.kindOf("ce:altar"));
        assertEquals(Optional.empty(), this.index.kindOf("minecraft:tripwire_hook"),
                "未声明的原版 id 不得被解释成任何自定义种类");
        assertEquals(Optional.empty(), this.index.kindOf(null));
    }

    @Test
    void customItemFlagOnlyMatchesItemKind() {
        this.index.applyDelta(new RenderMessages.RegistryDelta(1, List.of(
                new RenderMessages.ContentEntry((byte) 0, "ce:bellflower", ""),
                new RenderMessages.ContentEntry((byte) 1, "ce:rice_ball", ""),
                new RenderMessages.ContentEntry((byte) 2, "ce:altar", ""))));

        assertTrue(this.index.isCustomItem("ce:rice_ball"));
        assertFalse(this.index.isCustomItem("ce:bellflower"), "自定义方块不是物品");
        assertFalse(this.index.isCustomItem("ce:altar"), "自定义方块实体不是物品");
        assertFalse(this.index.isCustomItem("minecraft:tripwire_hook"));
        assertFalse(this.index.isCustomItem(null));
    }

    @Test
    void preloadMarksOnlyKnownIdsAndSurvivesReplacementForRemainingIds() {
        this.index.applyDelta(new RenderMessages.RegistryDelta(1, List.of(
                new RenderMessages.ContentEntry((byte) 1, "ce:rice_ball", ""),
                new RenderMessages.ContentEntry((byte) 1, "ce:noodles", ""))));

        final int unknown = this.index.markPreloaded(
                new RenderMessages.RenderPreload(1, List.of("ce:rice_ball", "ce:unknown")));
        assertEquals(1, unknown, "不在注册表内的 id 必须回报失败数");
        assertTrue(this.index.isPreloaded("ce:rice_ball"));
        assertFalse(this.index.isPreloaded("ce:noodles"));

        // 表整体替换后，只有仍然存在的 id 才继续算已预加载
        this.index.applyDelta(new RenderMessages.RegistryDelta(2, List.of(
                new RenderMessages.ContentEntry((byte) 1, "ce:noodles", ""))));
        assertFalse(this.index.isPreloaded("ce:rice_ball"));
        assertFalse(this.index.isPreloaded("ce:noodles"));
    }
}
