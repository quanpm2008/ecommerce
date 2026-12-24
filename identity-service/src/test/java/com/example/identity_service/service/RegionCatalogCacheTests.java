package com.example.identity_service.service;

import com.example.identity_service.dto.Province;
import com.example.identity_service.dto.Ward;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RegionCatalogCacheTests {

	private static final String VERSION = "regions-v1";

	@Test
	void usesVersionedCachedProvincesWithFreshMetadata() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked") ValueOperations<String, String> values = mock(ValueOperations.class);
		JsonMapper json = JsonMapper.builder().build();
		when(redis.opsForValue()).thenReturn(values);
		when(values.get("ecommerce:identity:regions:v1:regions-v1:provinces")).thenReturn("[{\"code\":\"01\",\"name\":\"Hà Nội\"}]");
		when(jdbc.query(anyString(), any(ResultSetExtractor.class))).thenAnswer(invocation -> {
			String sql = invocation.getArgument(0);
			ResultSetExtractor<?> extractor = invocation.getArgument(1);
			if (!sql.contains("region_dataset")) {
				throw new AssertionError("cached province listing must not query province rows");
			}
			var rs = mock(java.sql.ResultSet.class);
			when(rs.next()).thenReturn(true, false);
			when(rs.getString(1)).thenReturn(VERSION);
			return extractor.extractData(rs);
		});
		RegionCatalog catalog = new RegionCatalog(jdbc, Clock.fixed(Instant.parse("2026-12-24T00:00:00Z"), ZoneOffset.UTC), redis, json);
		ReflectionTestUtils.setField(catalog, "cacheEnabled", true);

		RegionCatalog.Snapshot<List<Province>> result = catalog.provinces();

		assertEquals(List.of(new Province("01", "Hà Nội")), result.items());
		assertEquals(VERSION, result.sourceVersion());
		assertEquals(Instant.parse("2026-12-24T00:00:00Z"), result.fetchedAt());
	}

	@Test
	void usesVersionedWardCacheAfterValidatingProvinceAgainstSeed() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked") ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(values);
		when(values.get("ecommerce:identity:regions:v1:regions-v1:provinces:01:wards"))
				.thenReturn("[{\"code\":\"00004\",\"name\":\"Ba Đình\",\"provinceCode\":\"01\"}]");
		org.mockito.Mockito.doAnswer(invocation -> {
			String sql = invocation.getArgument(0);
			ResultSetExtractor<?> extractor = invocation.getArgument(1);
			var rs = mock(java.sql.ResultSet.class);
			when(rs.next()).thenReturn(true, false);
			when(rs.getString(1)).thenReturn(VERSION);
			when(rs.getBoolean(2)).thenReturn(true);
			return extractor.extractData(rs);
		}).when(jdbc).query(anyString(), any(ResultSetExtractor.class), any(Object[].class));
		RegionCatalog catalog = new RegionCatalog(jdbc, Clock.systemUTC(), redis, JsonMapper.builder().build());
		ReflectionTestUtils.setField(catalog, "cacheEnabled", true);

		RegionCatalog.Snapshot<List<Ward>> result = catalog.wards("01");

		assertEquals(List.of(new Ward("00004", "Ba Đình", "01")), result.items());
		assertEquals(VERSION, result.sourceVersion());
		verify(values).get("ecommerce:identity:regions:v1:regions-v1:provinces:01:wards");
	}

	@Test
	void redisWriteFailureDoesNotFailTheAuthoritativeRead() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked") ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(values);
		when(values.get(anyString())).thenReturn(null);
		org.mockito.Mockito.doThrow(new DataAccessResourceFailureException("Redis unavailable"))
				.when(values).set(anyString(), anyString(), any(Duration.class));
		JsonMapper json = JsonMapper.builder().build();
		RegionCatalog catalog = new RegionCatalog(jdbc, Clock.systemUTC(), redis, json);
		ReflectionTestUtils.setField(catalog, "cacheEnabled", true);
		when(jdbc.query(anyString(), any(ResultSetExtractor.class))).thenAnswer(invocation -> {
			String sql = invocation.getArgument(0);
			ResultSetExtractor<?> extractor = invocation.getArgument(1);
			var rs = mock(java.sql.ResultSet.class);
			if (sql.contains("cross join region_provinces")) {
				when(rs.next()).thenReturn(true, true, false);
				when(rs.getString(1)).thenReturn(VERSION);
				when(rs.getString(2)).thenReturn("01", "79");
				when(rs.getString(3)).thenReturn("Hà Nội", "Hồ Chí Minh");
			}
			else {
				when(rs.next()).thenReturn(true, false);
				when(rs.getString(1)).thenReturn(VERSION);
			}
			return extractor.extractData(rs);
		});

		RegionCatalog.Snapshot<List<Province>> result = catalog.provinces();

		assertEquals(2, result.items().size());
		verify(values).set("ecommerce:identity:regions:v1:regions-v1:provinces", "[{\"code\":\"01\",\"name\":\"Hà Nội\"},{\"code\":\"79\",\"name\":\"Hồ Chí Minh\"}]", Duration.ofMinutes(10));
	}

}
