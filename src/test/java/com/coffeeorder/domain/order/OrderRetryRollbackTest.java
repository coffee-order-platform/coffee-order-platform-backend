package com.coffeeorder.domain.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.coffeeorder.domain.cart.entity.CartItem;
import com.coffeeorder.domain.cart.repository.CartItemRepository;
import com.coffeeorder.domain.menu.repository.MenuRepository;
import com.coffeeorder.domain.order.event.OrderCompletedEvent;
import com.coffeeorder.domain.point.entity.Point;
import com.coffeeorder.domain.point.repository.PointRepository;
import com.coffeeorder.domain.user.entity.User;
import com.coffeeorder.domain.user.repository.UserRepository;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.hibernate.exception.LockAcquisitionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 주문 재시도가 "다 쓴 뒤 교착된 시도"를 통째로 되돌리고 다시 해 돈을 한 번만 빼는지 (CodeRabbit PR #22).
 * 시도마다 실제 트랜잭션이 끝나야 하므로 롤백형(@Transactional) 테스트가 아니다 → 테스트 스키마에 커밋하고 끝나면 지운다.
 * 1번째 시도는 주문·주문 항목·사용 내역을 INSERT 하고 잔액을 메모리에서 뺀 뒤, 커밋 직전(BEFORE_COMMIT)에 교착 예외로 실패한다.
 * 롤백이 덜 되거나 요청 동안 열려 있는 엔티티 보관소(OSIV)에 1번째 시도의 잔액이 남으면 주문 2건 또는 잔액 1,000원이 된다.
 */
@SpringBootTest
@AutoConfigureMockMvc
class OrderRetryRollbackTest {

    /** 첫 주문의 커밋 직전에만 교착을 흉내 낸다. 그때 같은 트랜잭션에서 보이는 주문 행 수를 남겨 "실제로 쓰고 실패했는지" 확인한다. */
    @TestConfiguration
    static class FailFirstCommit {
        static final AtomicBoolean ARMED = new AtomicBoolean();
        static final AtomicInteger ORDERS_SEEN_BEFORE_FAILURE = new AtomicInteger(-1);

        @Bean
        Object failFirstCommitListener(JdbcTemplate jdbc) {
            return new Object() {
                @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
                void beforeCommit(OrderCompletedEvent event) {
                    if (ARMED.getAndSet(false)) {
                        ORDERS_SEEN_BEFORE_FAILURE.set(jdbc.queryForObject(
                                "SELECT COUNT(*) FROM orders WHERE user_id = ?", Integer.class, event.userId()));
                        throw new CannotAcquireLockException("lock", new LockAcquisitionException("lock",
                                new SQLException("Deadlock found when trying to get lock", "40001", 1213)));
                    }
                }
            };
        }
    }

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired PointRepository pointRepository;
    @Autowired CartItemRepository cartItemRepository;
    @Autowired MenuRepository menuRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired Clock clock;

    private Long userId;

    @AfterEach
    void 만든_데이터_지우기() {
        FailFirstCommit.ARMED.set(false);
        jdbc.update("DELETE FROM point_histories WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM order_items WHERE order_id IN (SELECT id FROM orders WHERE user_id = ?)", userId);
        jdbc.update("DELETE FROM orders WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM cart_items WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM points WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM users WHERE id = ?", userId);
        // 주문 커밋 후 처리가 오늘 날짜 키(Redis 1번 DB)에 판매 수량을 더하므로 같이 지운다(ConcurrencyRegressionTest 와 같은 방식)
        redis.delete("popular:menu:" + LocalDate.now(clock).format(DateTimeFormatter.BASIC_ISO_DATE));
    }

    @Test
    void 다_쓴_뒤_교착된_시도는_되돌려지고_재시도가_주문_1건_잔액_한_번만_뺀다() throws Exception {
        User user = userRepository.save(new User("주문롤백테스터"));
        userId = user.getId();
        pointRepository.save(new Point(user, 10_000));
        long americano = jdbc.queryForObject("SELECT id FROM menus WHERE name = '아메리카노' ORDER BY id LIMIT 1", Long.class);
        cartItemRepository.save(new CartItem(user, menuRepository.getReferenceById(americano), 1));
        FailFirstCommit.ORDERS_SEEN_BEFORE_FAILURE.set(-1);
        FailFirstCommit.ARMED.set(true);

        int status = mockMvc.perform(post("/api/users/{id}/orders", userId)).andReturn().getResponse().getStatus();

        assertThat(status).isEqualTo(201);
        assertThat(FailFirstCommit.ORDERS_SEEN_BEFORE_FAILURE.get()).as("1번째 시도가 주문을 실제로 쓴 뒤 실패했어야 한다").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE user_id = ?", Integer.class, userId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM order_items WHERE order_id IN (SELECT id FROM orders WHERE user_id = ?)",
                Integer.class, userId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT balance FROM points WHERE user_id = ?", Long.class, userId))
                .isEqualTo(5_500L);
        assertThat(jdbc.queryForList("SELECT balance_after FROM point_histories WHERE user_id = ?", Long.class, userId))
                .containsExactly(5_500L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cart_items WHERE user_id = ?", Integer.class, userId))
                .isZero();
    }
}
