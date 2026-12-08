package iselm1.auth;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 비밀번호 대입을 늦춘다. 실패를 세 가지 기준으로 따로 센다.
 * <ul>
 *   <li>아이디 + IP: maxFailures 번 실패하면 lockDuration 동안 그 IP 에서 그 아이디로 로그인 불가.
 *       다른 IP(실제 주인)는 막히지 않으므로 남의 계정을 일부러 잠그기 어렵다.</li>
 *   <li>IP: 여러 아이디에 걸쳐 ipMaxFailures 번 실패하면 ipLockDuration 동안 그 IP 의 모든 로그인 불가
 *       (비밀번호 하나로 여러 아이디를 시도하는 공격). 자기 계정으로 로그인에 성공해도 줄지 않는다.</li>
 *   <li>아이디: 여러 IP 에서 accountMaxFailures 번 실패하면 lockDuration 동안 그 아이디 로그인 불가 (분산 공격).</li>
 * </ul>
 * 실패 횟수는 첫 실패부터 window 가 지나거나 잠금이 풀리면 처음부터 다시 센다.
 * 서버 메모리에만 기록하고(재시작하면 초기화), 기록이 많아지면 끝난 기록부터 지워 메모리가 계속 늘지 않게 한다.
 * IP 는 Nginx 뒤에서 request.getRemoteAddr() (server.forward-headers-strategy=native 가 X-Forwarded-For 로 바꿔 줌).
 */
@Component
public class LoginAttemptLimiter {

    /** 이 수를 넘으면 끝난 기록을 지운다 */
    static final int CLEANUP_THRESHOLD = 10_000;
    /** 지운 뒤에도 넘으면 잠기지 않은 기록은 모두 버린다 (대량의 가짜 아이디·IP 로 메모리를 채우는 경우) */
    static final int HARD_LIMIT = 50_000;

    private record State(int failures, Instant firstFailure, Instant lockedUntil) {}

    private record Rule(String prefix, int maxFailures, Duration lockDuration) {}

    private final Map<String, State> states = new ConcurrentHashMap<>();
    private final Rule pairRule;
    private final Rule ipRule;
    private final Rule accountRule;
    private final Duration window;
    private final Clock clock;

    @Autowired
    public LoginAttemptLimiter(AuthProperties properties) {
        this(properties, Clock.systemUTC());
    }

    LoginAttemptLimiter(AuthProperties properties, Clock clock) {
        AuthProperties.Login login = properties.login();
        this.pairRule = new Rule("p:", login.maxFailures(), login.lockDuration());
        this.ipRule = new Rule("i:", login.ipMaxFailures(), login.ipLockDuration());
        this.accountRule = new Rule("a:", login.accountMaxFailures(), login.lockDuration());
        this.window = login.window();
        this.clock = clock;
    }

    /** 세 기준 중 하나라도 잠겨 있으면 가장 긴 남은 초, 아니면 0 */
    public long lockedSeconds(String username, String ip) {
        Instant now = clock.instant();
        long seconds = 0;
        for (String key : keys(username, ip)) {
            State state = states.get(key);
            if (state != null && state.lockedUntil() != null && state.lockedUntil().isAfter(now)) {
                seconds = Math.max(seconds, Duration.between(now, state.lockedUntil()).toSeconds() + 1);
            }
        }
        return seconds;
    }

    public void recordFailure(String username, String ip) {
        Instant now = clock.instant();
        String[] keys = keys(username, ip);
        Rule[] rules = {pairRule, ipRule, accountRule};
        for (int i = 0; i < keys.length; i++) {
            Rule rule = rules[i];
            states.compute(keys[i], (k, old) -> {
                boolean fresh = old == null || expired(old, now);
                int failures = fresh ? 1 : old.failures() + 1;
                Instant first = fresh ? now : old.firstFailure();
                Instant lockedUntil = failures >= rule.maxFailures() ? now.plus(rule.lockDuration())
                        : (fresh ? null : old.lockedUntil());
                return new State(failures, first, lockedUntil);
            });
        }
        if (states.size() > CLEANUP_THRESHOLD) cleanup(now);
    }

    /** 로그인 성공: 그 아이디의 기록은 지우고, IP 기록은 남긴다 (자기 계정 로그인으로 IP 실패 수를 지우지 못하게) */
    public void recordSuccess(String username, String ip) {
        String[] keys = keys(username, ip);
        states.remove(keys[0]);
        states.remove(keys[2]);
    }

    int size() {
        return states.size();
    }

    /** 잠겨 있지 않고 첫 실패부터 window 가 지났거나, 잠금이 풀린 기록 */
    private boolean expired(State state, Instant now) {
        if (state.lockedUntil() != null) return !state.lockedUntil().isAfter(now);
        return !state.firstFailure().plus(window).isAfter(now);
    }

    private void cleanup(Instant now) {
        states.entrySet().removeIf(e -> expired(e.getValue(), now));
        if (states.size() > HARD_LIMIT) {
            states.entrySet().removeIf(e -> e.getValue().lockedUntil() == null);
        }
    }

    private String[] keys(String username, String ip) {
        String user = username == null ? "" : username.strip().toLowerCase(Locale.ROOT);
        String addr = ip == null ? "" : ip;
        return new String[]{pairRule.prefix() + user + "|" + addr, ipRule.prefix() + addr, accountRule.prefix() + user};
    }
}
