package org.example.sqlite.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.ref.WeakReference;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * JDBC {@link Function.Aggregate}/{@link Function.Window} 를 GC 경로로 옮긴 뒤의 의미 검증.
 *
 * <p>그룹(aggregate context)마다 등록 인스턴스의 clone 이 만들어져 WasmGC 브리지 externref 테이블에 보관되고,
 * xFinal 에서 풀려 JVM GC 로 회수된다 (xerial 네이티브 드라이버와 같은 clone-per-group 의미).
 */
public class AggregateGcTest {
    private Connection conn;
    private Statement stat;

    @BeforeEach
    public void connect() throws Exception {
        conn = DriverManager.getConnection("jdbc:sqlite:");
        stat = conn.createStatement();
        stat.executeUpdate("create table t (g, a, b)");
        for (int i = 1; i <= 10; i++) {
            stat.executeUpdate("insert into t values (" + (i % 3) + ", " + i + ", " + (i * 100) + ")");
        }
    }

    @AfterEach
    public void close() throws SQLException {
        stat.close();
        conn.close();
    }

    /** 가변 필드를 가진 전형적인 xerial 스타일 집계. */
    static class MySum extends Function.Aggregate {
        static final List<WeakReference<MySum>> live = Collections.synchronizedList(new ArrayList<>());
        private long val = 0;
        private boolean tracked = false;

        @Override
        public void xStep() throws SQLException {
            if (!tracked) {
                tracked = true;
                live.add(new WeakReference<>(this));
            }
            val += value_long(0);
        }

        @Override
        public void xFinal() throws SQLException {
            result(val);
        }
    }

    private List<long[]> rows(String sql) throws SQLException {
        List<long[]> out = new ArrayList<>();
        try (ResultSet rs = stat.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                long[] r = new long[n];
                for (int i = 0; i < n; i++) r[i] = rs.getLong(i + 1);
                out.add(r);
            }
        }
        return out;
    }

    @Test
    public void groupsHaveIndependentState() throws SQLException {
        Function.create(conn, "mySum", new MySum());
        List<long[]> mine = rows("select g, mySum(a) from t group by g order by g");
        List<long[]> builtin = rows("select g, sum(a) from t group by g order by g");
        assertThat(mine).hasSize(3);
        for (int i = 0; i < 3; i++) assertThat(mine.get(i)).containsExactly(builtin.get(i));
    }

    @Test
    public void repeatedQueryDoesNotCarryState() throws SQLException {
        Function.create(conn, "mySum", new MySum());
        for (int k = 0; k < 3; k++) {
            assertThat(rows("select mySum(a) from t").get(0)[0]).isEqualTo(55L);
        }
    }

    @Test
    public void twoCallsInOneSelect() throws SQLException {
        Function.create(conn, "mySum", new MySum());
        assertThat(rows("select mySum(a), mySum(b) from t").get(0)).containsExactly(55L, 5500L);
    }

    @Test
    public void emptyInputUsesFreshInstance() throws SQLException {
        Function.create(conn, "mySum", new MySum());
        assertThat(rows("select mySum(a) from t").get(0)[0]).isEqualTo(55L);
        assertThat(rows("select mySum(a) from t where a < 0").get(0)[0]).isEqualTo(0L);
    }

    @Test
    public void windowPartitionsHaveIndependentState() throws SQLException {
        Function.create(
                conn,
                "wSum",
                new Function.Window() {
                    private long val = 0;

                    @Override
                    public void xStep() throws SQLException {
                        val += value_long(0);
                    }

                    @Override
                    public void xInverse() throws SQLException {
                        val -= value_long(0);
                    }

                    @Override
                    public void xValue() throws SQLException {
                        result(val);
                    }

                    @Override
                    public void xFinal() throws SQLException {
                        result(val);
                    }
                });
        String frame = " over (partition by g order by a rows between 1 preceding and 1 following)";
        List<long[]> mine = rows("select g, a, wSum(a)" + frame + " from t order by g, a");
        List<long[]> builtin = rows("select g, a, sum(a)" + frame + " from t order by g, a");
        assertThat(mine).hasSize(10);
        for (int i = 0; i < mine.size(); i++) assertThat(mine.get(i)).containsExactly(builtin.get(i));
    }

    @Test
    public void errorInStepReleasesGroupState() throws SQLException {
        Function.create(
                conn,
                "boom",
                new Function.Aggregate() {
                    @Override
                    public void xStep() throws SQLException {
                        if (value_long(0) == 7) throw new SQLException("boom at 7");
                    }

                    @Override
                    public void xFinal() throws SQLException {
                        result(1);
                    }
                });
        try {
            rows("select boom(a) from t");
        } catch (SQLException expected) {
            assertThat(expected.getMessage()).contains("boom");
        }
        // 오류 뒤에도 커넥션과 다른 집계는 정상
        Function.create(conn, "mySum", new MySum());
        assertThat(rows("select mySum(a) from t").get(0)[0]).isEqualTo(55L);
    }

    @Test
    public void groupInstancesAreReclaimedByGc() throws Exception {
        MySum.live.clear();
        Function.create(conn, "mySum", new MySum());
        for (int k = 0; k < 20; k++) rows("select g, mySum(a) from t group by g");
        assertThat(MySum.live).hasSize(60);
        for (int i = 0; i < 50 && MySum.live.stream().anyMatch(r -> r.get() != null); i++) {
            System.gc();
            Thread.sleep(20);
        }
        long alive = MySum.live.stream().filter(r -> r.get() != null).count();
        assertThat(alive).as("GC 되지 않은 그룹 인스턴스").isZero();
    }
}
