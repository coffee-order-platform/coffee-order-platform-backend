package com.coffeeorder.domain.order;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.coffeeorder.domain.cart.entity.CartItem;
import com.coffeeorder.domain.cart.repository.CartItemRepository;
import com.coffeeorder.domain.menu.repository.MenuRepository;
import com.coffeeorder.domain.order.service.OrderService;
import com.coffeeorder.domain.point.entity.Point;
import com.coffeeorder.domain.point.repository.PointRepository;
import com.coffeeorder.domain.user.entity.User;
import com.coffeeorder.domain.user.repository.UserRepository;
import jakarta.persistence.EntityManager;
import java.sql.SQLException;
import org.hibernate.exception.LockAcquisitionException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

/**
 * 주문 컨트롤러가 재시도기를 거치는지: 교착 1번은 다시 해서 주문되고, 2번이면 409 (2026-11-30 결정).
 * 서비스가 교착 예외를 던지게 흉내 낸다(실제 교착은 시연 부하에서 1건 발견, 재현은 타이밍 의존이라 넣지 않음).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class OrderRetryWiringTest {

    private static final String CONFLICT =
            "{\"status\":409,\"code\":\"CART_UPDATE_CONFLICT\",\"message\":\"장바구니가 동시에 수정되었습니다. 다시 시도해 주세요.\"}";

    @MockitoSpyBean OrderService orderService;
    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired PointRepository pointRepository;
    @Autowired CartItemRepository cartItemRepository;
    @Autowired MenuRepository menuRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;

    private User user;

    @BeforeEach
    void 준비() {
        user = userRepository.saveAndFlush(new User("주문재시도테스터"));
        pointRepository.saveAndFlush(new Point(user, 10_000));
        long americano = jdbc.queryForObject("SELECT id FROM menus WHERE name = '아메리카노' ORDER BY id LIMIT 1", Long.class);
        cartItemRepository.saveAndFlush(new CartItem(user, menuRepository.getReferenceById(americano), 1));
    }

    /** 스프링이 MySQL 교착을 감싸 던지는 모양: CannotAcquireLockException ← Hibernate LockAcquisitionException ← SQLException(40001, 1213) */
    private static CannotAcquireLockException deadlock() {
        return new CannotAcquireLockException("lock",
                new LockAcquisitionException("lock", new SQLException("Deadlock found when trying to get lock", "40001", 1213)));
    }

    @Test
    void 교착이_1번이면_다시_시도해_주문된다() throws Exception {
        doThrow(deadlock()).doCallRealMethod().when(orderService).order(anyLong());

        MockHttpServletResponse res = order();

        assertThat(res.getStatus()).isEqualTo(201);
        verify(orderService, times(2)).order(user.getId());
        entityManager.flush();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE user_id = ?", Integer.class, user.getId()))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT balance FROM points WHERE user_id = ?", Long.class, user.getId()))
                .isEqualTo(5_500L);
    }

    @Test
    void 교착이_2번이면_409이고_더_시도하지_않는다() throws Exception {
        doThrow(deadlock()).when(orderService).order(anyLong());

        MockHttpServletResponse res = order();

        assertThat(res.getStatus()).isEqualTo(409);
        assertThat(res.getContentAsString(UTF_8)).isEqualTo(CONFLICT);
        verify(orderService, times(2)).order(user.getId());
    }

    private MockHttpServletResponse order() throws Exception {
        return mockMvc.perform(post("/api/users/{id}/orders", user.getId())).andReturn().getResponse();
    }
}
