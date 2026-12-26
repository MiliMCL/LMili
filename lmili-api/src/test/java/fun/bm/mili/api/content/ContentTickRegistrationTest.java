package fun.bm.mili.api.content;

import org.bukkit.World;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 内容 tick 注册参数回归测试。
 *
 * <p>守护契约中的「匹配谓词」语义：默认恒真；显式谓词决定某追踪位置本轮是否执行，
 * 谓词异常按不匹配处理以避免污染区域 tick 线程。</p>
 */
class ContentTickRegistrationTest {

    private final World world = mock(World.class);

    private ContentTickContext context(final String contentId) {
        return new ContentTickContext(this.world, 1, 2, 3, contentId);
    }

    @Test
    void legacyConstructorAcceptsEveryTrackedPosition() {
        final AtomicInteger calls = new AtomicInteger();
        final ContentTickRegistration registration = new ContentTickRegistration(
                "ce:bellflower", 20, 4, ctx -> calls.incrementAndGet());

        assertTrue(registration.matches(this.context("ce:bellflower")));
        assertEquals(4, registration.effectiveBudgetMillis(), "显式预算必须生效");
    }

    @Test
    void matcherGatesExecutionPerPosition() {
        final ContentTickRegistration registration = new ContentTickRegistration(
                "ce:bellflower", 20, 0,
                ctx -> { throw new AssertionError("不应被执行到"); },
                ctx -> ctx.x() > 16);

        assertFalse(registration.matches(this.context("ce:bellflower")), "x=1 不应匹配");
        assertEquals(ContentTickRegistration.DEFAULT_BUDGET_MILLIS,
                registration.effectiveBudgetMillis(), "预算 0 应回落默认值");
    }

    @Test
    void throwingMatcherIsTreatedAsNonMatch() {
        final ContentTickRegistration registration = new ContentTickRegistration(
                "ce:bellflower", 20, 0,
                ctx -> { },
                ctx -> { throw new IllegalStateException("world state unavailable"); });

        assertFalse(registration.matches(this.context("ce:bellflower")));
    }

    @Test
    void invalidArgumentsAreRejected() {
        final ContentTickHandler handler = ctx -> { };
        assertThrows(IllegalArgumentException.class,
                () -> new ContentTickRegistration("ce:bellflower", 0, 0, handler));
        assertThrows(IllegalArgumentException.class,
                () -> new ContentTickRegistration("ce:bellflower", 1, -1, handler));
        assertThrows(NullPointerException.class,
                () -> new ContentTickRegistration(null, 1, 0, handler));
        assertThrows(NullPointerException.class,
                () -> new ContentTickRegistration("ce:bellflower", 1, 0, handler, null));
    }
}
