import com.xrwarp.model.FirstJoinPlan;
import com.xrwarp.model.FirstJoinRecord;

import java.util.UUID;

/**
 * 首次进服计划/记录纯逻辑测试：过期、四格容差、非法坐标、状态校验。
 * 不依赖 Bukkit；用法：java FirstJoinPlanTest
 */
public final class FirstJoinPlanTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        UUID id = UUID.randomUUID();
        long now = System.currentTimeMillis();
        FirstJoinPlan plan = new FirstJoinPlan(id, "world", 12.5, 70.0, -8.5, 90f, 0f, now);

        check("新建计划在有效期内", plan.fresh(now + 1_000, 60_000));
        check("计划在 TTL 边界有效", plan.fresh(now + 60_000, 60_000));
        check("计划超过 TTL 过期", !plan.fresh(now + 60_001, 60_000));
        check("零 TTL 至少也要过期", !plan.fresh(now + 2, 0));
        check("同世界同坐标匹配", plan.matches("world", 12.5, 70.0, -8.5));
        check("世界名忽略大小写", plan.matches("WORLD", 12.5, 70.0, -8.5));
        check("相邻方块内匹配", plan.matches("world", 15.9, 70.0, -8.5));
        check("超出容差拒绝", !plan.matches("world", 16.6, 70.0, -8.5));
        check("跨世界拒绝", !plan.matches("world_nether", 12.5, 70.0, -8.5));
        check("空世界拒绝", !plan.matches(null, 12.5, 70.0, -8.5));
        check("空世界名拒绝", !plan.matches("", 12.5, 70.0, -8.5));
        check("四格边界匹配", plan.matches("world", 16.5, 70.0, -8.5));
        check("NaN 坐标拒绝", !plan.matches("world", Double.NaN, 70.0, -8.5));
        check("无穷坐标拒绝", !plan.matches("world", 12.5, Double.POSITIVE_INFINITY, -8.5));
        check("负 TTL 立即过期", !plan.fresh(now + 2, -10));

        FirstJoinRecord pending = new FirstJoinRecord(id, "world", 12.5, 70.0, -8.5,
                90f, 0f, FirstJoinRecord.State.PENDING, now);
        check("合法 PENDING 记录通过", pending.valid());
        check("记录转计划保留坐标与时间", pending.toPlan().matches("world", 12.5, 70.0, -8.5)
                && pending.toPlan().createdAt() == now);
        check("DONE 状态单独保留", new FirstJoinRecord(id, "world", 0, 64, 0, 0f, 0f,
                FirstJoinRecord.State.DONE, now).state() == FirstJoinRecord.State.DONE);
        check("空 UUID 记录非法", !new FirstJoinRecord(null, "world", 0, 64, 0, 0f, 0f,
                FirstJoinRecord.State.DONE, now).valid());
        check("空世界记录非法", !new FirstJoinRecord(id, " ", 0, 64, 0, 0f, 0f,
                FirstJoinRecord.State.DONE, now).valid());
        check("带制表符世界名非法", !new FirstJoinRecord(id, "world\tbad", 0, 64, 0, 0f, 0f,
                FirstJoinRecord.State.DONE, now).valid());
        check("超过数据库列宽的世界名非法", !new FirstJoinRecord(id, "w".repeat(129), 0, 64, 0, 0f, 0f,
                FirstJoinRecord.State.DONE, now).valid());
        check("NaN 记录非法", !new FirstJoinRecord(id, "world", Double.NaN, 64, 0, 0f, 0f,
                FirstJoinRecord.State.DONE, now).valid());
        check("俯仰越界记录非法", !new FirstJoinRecord(id, "world", 0, 64, 0, 0f, 91f,
                FirstJoinRecord.State.DONE, now).valid());

        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed > 0) System.exit(1);
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("[通过] " + name);
        } else {
            failed++;
            System.out.println("[失败] " + name);
        }
    }
}
