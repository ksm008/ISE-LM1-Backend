package iselm1.auth;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class LoginAttemptLimiterTest {

    /** 시험 중에 시간을 앞으로 돌릴 수 있는 시계 */
    static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-08T00:00:00Z");

        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
        void advance(Duration d) { now = now.plus(d); }
    }

    private final MutableClock clock = new MutableClock();
    private final LoginAttemptLimiter limiter = new LoginAttemptLimiter(new AuthProperties(
            "http://localhost", null, null, null, null,
            new AuthProperties.Login(5, Duration.ofMinutes(5), 20, Duration.ofMinutes(15), 50, Duration.ofMinutes(15))),
            clock);

    private void fail(String user, String ip, int times) {
        for (int i = 0; i < times; i++) limiter.recordFailure(user, ip);
    }

    @Test
    void 같은_IP에서_같은_아이디로_5번_틀리면_그_IP만_잠긴다() {
        fail("kim", "1.1.1.1", 4);
        assertThat(limiter.lockedSeconds("kim", "1.1.1.1")).isZero();
        fail("kim", "1.1.1.1", 1);
        assertThat(limiter.lockedSeconds("kim", "1.1.1.1")).isBetween(299L, 301L);
        assertThat(limiter.lockedSeconds("KIM", "1.1.1.1")).isPositive(); // 대소문자 무시
        assertThat(limiter.lockedSeconds("kim", "2.2.2.2")).isZero();     // 실제 주인은 다른 IP

        clock.advance(Duration.ofMinutes(5).plusSeconds(1));
        assertThat(limiter.lockedSeconds("kim", "1.1.1.1")).isZero();
    }

    @Test
    void 한_IP에서_여러_아이디로_20번_틀리면_그_IP의_모든_로그인이_잠긴다() {
        for (int i = 0; i < 20; i++) limiter.recordFailure("user" + i, "3.3.3.3");
        assertThat(limiter.lockedSeconds("anyone", "3.3.3.3")).isBetween(899L, 901L);
        assertThat(limiter.lockedSeconds("anyone", "4.4.4.4")).isZero();
    }

    @Test
    void 자기_계정_로그인_성공으로_IP_실패_수를_지울_수_없다() {
        for (int i = 0; i < 19; i++) limiter.recordFailure("victim" + i, "5.5.5.5");
        limiter.recordSuccess("attacker", "5.5.5.5");
        limiter.recordFailure("victim-last", "5.5.5.5");
        assertThat(limiter.lockedSeconds("attacker", "5.5.5.5")).isPositive();
    }

    @Test
    void 성공하면_아이디_기록은_지워진다() {
        fail("lee", "6.6.6.6", 4);
        limiter.recordSuccess("lee", "6.6.6.6");
        fail("lee", "6.6.6.6", 4);
        assertThat(limiter.lockedSeconds("lee", "6.6.6.6")).isZero();
    }

    @Test
    void 여러_IP에서_한_아이디로_50번_틀리면_아이디가_잠긴다() {
        for (int i = 0; i < 50; i++) limiter.recordFailure("admin", "10.0.0." + i);
        assertThat(limiter.lockedSeconds("admin", "9.9.9.9")).isBetween(299L, 301L);
    }

    @Test
    void 첫_실패부터_window_가_지나면_다시_센다() {
        fail("park", "7.7.7.7", 4);
        clock.advance(Duration.ofMinutes(16));
        fail("park", "7.7.7.7", 4);
        assertThat(limiter.lockedSeconds("park", "7.7.7.7")).isZero();
    }

    @Test
    void 기록이_많아지면_끝난_기록부터_지운다() {
        for (int i = 0; i < LoginAttemptLimiter.CLEANUP_THRESHOLD / 3 + 10; i++) {
            limiter.recordFailure("u" + i, "ip" + i);
        }
        clock.advance(Duration.ofMinutes(16));
        limiter.recordFailure("new", "new-ip");
        assertThat(limiter.size()).isEqualTo(3);
    }
}
