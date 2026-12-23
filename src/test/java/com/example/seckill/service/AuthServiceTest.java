package com.example.seckill.service;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.dto.LoginRequest;
import com.example.seckill.dto.RegisterRequest;
import com.example.seckill.entity.User;
import com.example.seckill.mapper.UserMapper;
import com.example.seckill.security.JwtProperties;
import com.example.seckill.security.JwtUtil;
import com.example.seckill.security.LoginUser;
import com.example.seckill.security.UserContext;
import com.example.seckill.vo.LoginVO;
import com.example.seckill.vo.UserVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    @Mock
    private UserMapper userMapper;

    private PasswordEncoder passwordEncoder;
    private JwtUtil jwtUtil;
    private AuthService authService;

    @BeforeEach
    void setUp() {
        passwordEncoder = new BCryptPasswordEncoder(4);
        JwtProperties properties = new JwtProperties();
        properties.setSecret("unit-test-secret-key-at-least-32-bytes-2026");
        properties.setExpire(Duration.ofHours(2));
        properties.setIssuer("seckill-test");
        jwtUtil = new JwtUtil(properties);
        authService = new AuthService(userMapper, passwordEncoder, jwtUtil);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void registerHashesPasswordAndReturnsSafeUserInfo() {
        RegisterRequest request = registerRequest("alice_01", "Passw0rd!", "13800000001");
        when(userMapper.selectCount(any())).thenReturn(0L);

        AtomicReference<User> inserted = new AtomicReference<>();
        doAnswer(invocation -> {
            User user = invocation.getArgument(0);
            user.setId(7L);
            user.setCreatedAt(LocalDateTime.of(2026, 12, 23, 10, 0));
            inserted.set(user);
            return 1;
        }).when(userMapper).insert(any(User.class));
        when(userMapper.selectById(7L)).thenAnswer(invocation -> inserted.get());

        UserVO result = authService.register(request);

        ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
        verify(userMapper).insert(captor.capture());
        User saved = captor.getValue();
        assertNotEquals("Passw0rd!", saved.getPassword());
        assertTrue(passwordEncoder.matches("Passw0rd!", saved.getPassword()));
        assertEquals(User.ROLE_USER, saved.getRole());
        assertEquals(1, saved.getStatus());
        assertEquals(7L, result.getId());
        assertEquals("alice_01", result.getUsername());
        assertEquals("USER", result.getRole());
        assertEquals("13800000001", result.getPhone());
        assertNotNull(result.getCreatedAt());
    }

    @Test
    void registerRejectsDuplicateUsername() {
        when(userMapper.selectCount(any())).thenReturn(1L);

        BizException exception = assertThrows(BizException.class,
                () -> authService.register(registerRequest("alice_01", "Passw0rd!", null)));

        assertEquals(ErrorCode.CONFLICT, exception.getErrorCode());
        assertEquals("用户名已存在", exception.getMessage());
        verify(userMapper, never()).insert(any(User.class));
    }

    @Test
    void registerHandlesConcurrentDuplicateKey() {
        when(userMapper.selectCount(any())).thenReturn(0L);
        doThrow(new DuplicateKeyException("duplicate username")).when(userMapper).insert(any(User.class));

        BizException exception = assertThrows(BizException.class,
                () -> authService.register(registerRequest("alice_01", "Passw0rd!", null)));

        assertEquals(ErrorCode.CONFLICT, exception.getErrorCode());
        assertEquals("用户名已存在", exception.getMessage());
    }

    @Test
    void loginReturnsTokenForValidCredentials() {
        User user = user(9L, "bob_01", "Passw0rd!", "USER", 1);
        when(userMapper.selectOne(any())).thenReturn(user);
        LoginRequest request = new LoginRequest();
        request.setUsername("bob_01");
        request.setPassword("Passw0rd!");

        LoginVO result = authService.login(request);

        assertNotNull(result.getToken());
        assertEquals("Bearer", result.getTokenType());
        assertEquals(7200L, result.getExpiresIn());
        assertEquals(9L, result.getUserId());
        assertEquals("USER", result.getRole());
        assertEquals("9", jwtUtil.parseToken(result.getToken()).getSubject());
    }

    @Test
    void loginRejectsWrongPasswordWithGenericMessage() {
        User user = user(9L, "bob_01", "Passw0rd!", "USER", 1);
        when(userMapper.selectOne(any())).thenReturn(user);
        LoginRequest request = new LoginRequest();
        request.setUsername("bob_01");
        request.setPassword("WrongPass1");

        BizException exception = assertThrows(BizException.class, () -> authService.login(request));

        assertEquals(ErrorCode.PARAM_ERROR, exception.getErrorCode());
        assertEquals("用户名或密码错误", exception.getMessage());
    }

    @Test
    void loginRejectsUnknownUsernameWithGenericMessage() {
        when(userMapper.selectOne(any())).thenReturn(null);
        LoginRequest request = new LoginRequest();
        request.setUsername("nobody");
        request.setPassword("Passw0rd!");

        BizException exception = assertThrows(BizException.class, () -> authService.login(request));

        assertEquals(ErrorCode.PARAM_ERROR, exception.getErrorCode());
        assertEquals("用户名或密码错误", exception.getMessage());
    }

    @Test
    void loginRejectsDisabledUser() {
        User user = user(9L, "bob_01", "Passw0rd!", "USER", 0);
        when(userMapper.selectOne(any())).thenReturn(user);
        LoginRequest request = new LoginRequest();
        request.setUsername("bob_01");
        request.setPassword("Passw0rd!");

        BizException exception = assertThrows(BizException.class, () -> authService.login(request));

        assertEquals(ErrorCode.FORBIDDEN, exception.getErrorCode());
        assertEquals("账号已被禁用", exception.getMessage());
    }

    @Test
    void meReturnsCurrentUserFromContext() {
        UserContext.set(new LoginUser(5L, "carol_01", "USER"));
        when(userMapper.selectById(5L)).thenReturn(user(5L, "carol_01", "Passw0rd!", "USER", 1));

        UserVO result = authService.me();

        assertEquals(5L, result.getId());
        assertEquals("carol_01", result.getUsername());
        assertEquals("USER", result.getRole());
        assertFalse(result.getUsername().isBlank());
    }

    @Test
    void meRejectsWhenNoLoginUser() {
        BizException exception = assertThrows(BizException.class, () -> authService.me());
        assertEquals(ErrorCode.UNAUTHORIZED, exception.getErrorCode());
    }

    private RegisterRequest registerRequest(String username, String password, String phone) {
        RegisterRequest request = new RegisterRequest();
        request.setUsername(username);
        request.setPassword(password);
        request.setPhone(phone);
        return request;
    }

    private User user(Long id, String username, String rawPassword, String role, Integer status) {
        User user = new User();
        user.setId(id);
        user.setUsername(username);
        user.setPassword(passwordEncoder.encode(rawPassword));
        user.setPhone("13800000001");
        user.setRole(role);
        user.setStatus(status);
        user.setCreatedAt(LocalDateTime.of(2026, 12, 23, 10, 0));
        return user;
    }
}
