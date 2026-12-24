package com.example.identity_service.service;

import com.example.identity_service.dto.Province;
import com.example.identity_service.dto.Ward;
import com.example.identity_service.exception.ApiException;
import com.example.identity_service.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The administrative regions seeded in Identity's database (P-26, API §6.1 "Nguồn dữ liệu địa giới", migration V8):
 * provinces and the wards of a province, from one dataset version. The region endpoints, the address book and order
 * snapshots all read it; nothing calls an external source.
 * <ul>
 * <li>Seed missing or unreadable → 503 {@code REGION_SOURCE_UNAVAILABLE}, never a guess that a code is wrong.</li>
 * <li>422 {@code INVALID_REGION} only when the seed is there and confirms the code or relation is wrong.</li>
 * </ul>
 * {@code fetchedAt} in the meta is when this read happened; {@code sourceVersion} is the seed's version.
 */
@Component
@RequiredArgsConstructor
public class RegionCatalog {

	private static final Duration CACHE_TTL = Duration.ofMinutes(10);

	private static final String CACHE_PREFIX = "ecommerce:identity:regions:v1:";

	private static final TypeReference<List<Province>> PROVINCES_TYPE = new TypeReference<>() {};

	private static final TypeReference<List<Ward>> WARDS_TYPE = new TypeReference<>() {};

	private final JdbcTemplate jdbc;

	private final Clock clock;

	private final StringRedisTemplate redis;

	private final JsonMapper json;

	@Value("${cache.redis.enabled:false}")
	private boolean cacheEnabled;

	public Snapshot<List<Province>> provinces() {
		if (!cacheEnabled) {
			return read(() -> jdbc.query("""
					select dataset.version, p.province_code, p.name
					from (select version from region_dataset order by loaded_at desc limit 1) dataset
					cross join region_provinces p order by p.province_code
					""", rs -> {
				if (!rs.next()) {
					throw unavailable();
				}
				String version = rs.getString(1);
				List<Province> provinces = new ArrayList<>();
				do {
					provinces.add(new Province(rs.getString(2), rs.getString(3)));
				} while (rs.next());
				return new Snapshot<>(provinces, version, clock.instant());
			}));
		}
		String version = currentVersion();
		String key = CACHE_PREFIX + version + ":provinces";
		List<Province> cached = cached(key, PROVINCES_TYPE);
		if (cached != null) {
			return new Snapshot<>(cached, version, clock.instant());
		}
		Snapshot<List<Province>> snapshot = read(() -> jdbc.query("""
				select dataset.version, p.province_code, p.name
				from (select version from region_dataset order by loaded_at desc limit 1) dataset
				cross join region_provinces p order by p.province_code
				""", rs -> {
			if (!rs.next()) {
				throw unavailable();
			}
			String sourceVersion = rs.getString(1);
			List<Province> provinces = new ArrayList<>();
			do {
				provinces.add(new Province(rs.getString(2), rs.getString(3)));
			} while (rs.next());
			return new Snapshot<>(provinces, sourceVersion, clock.instant());
		}));
		store(CACHE_PREFIX + snapshot.sourceVersion() + ":provinces", snapshot.items());
		return snapshot;
	}

	/** Wards of a province; a province the seed does not know is {@code INVALID_REGION}. */
	public Snapshot<List<Ward>> wards(String provinceCode) {
		if (!cacheEnabled) {
			return read(() -> jdbc.query("""
					select dataset.version, p.province_code, w.ward_code, w.name
					from (select version from region_dataset order by loaded_at desc limit 1) dataset
					left join region_provinces p on p.province_code = ?
					left join region_wards w on w.province_code = p.province_code
					order by w.name
					""", rs -> {
				if (!rs.next()) {
					throw unavailable();
				}
				String version = rs.getString(1);
				if (rs.getString(2) == null) {
					throw ApiException.forField(ErrorCode.INVALID_REGION, "provinceCode", "UNKNOWN_PROVINCE");
				}
				List<Ward> wards = new ArrayList<>();
				do {
					String wardCode = rs.getString(3);
					if (wardCode != null) {
						wards.add(new Ward(wardCode, rs.getString(4), provinceCode));
					}
				} while (rs.next());
				return new Snapshot<>(wards, version, clock.instant());
			}, provinceCode));
		}
		String version = read(() -> jdbc.query("""
				select dataset.version, exists(select 1 from region_provinces where province_code = ?)
				from (select version from region_dataset order by loaded_at desc limit 1) dataset
				""", rs -> {
			if (!rs.next()) {
				throw unavailable();
			}
			if (!rs.getBoolean(2)) {
				throw ApiException.forField(ErrorCode.INVALID_REGION, "provinceCode", "UNKNOWN_PROVINCE");
			}
			return rs.getString(1);
		}, provinceCode));
		String key = CACHE_PREFIX + version + ":provinces:" + provinceCode + ":wards";
		List<Ward> cached = cached(key, WARDS_TYPE);
		if (cached != null) {
			return new Snapshot<>(cached, version, clock.instant());
		}
		Snapshot<List<Ward>> snapshot = read(() -> jdbc.query("""
				select dataset.version, p.province_code, w.ward_code, w.name
				from (select version from region_dataset order by loaded_at desc limit 1) dataset
				left join region_provinces p on p.province_code = ?
				left join region_wards w on w.province_code = p.province_code
				order by w.name
				""", rs -> {
			if (!rs.next()) {
				throw unavailable();
			}
			String sourceVersion = rs.getString(1);
			if (rs.getString(2) == null) {
				throw ApiException.forField(ErrorCode.INVALID_REGION, "provinceCode", "UNKNOWN_PROVINCE");
			}
			List<Ward> wards = new ArrayList<>();
			do {
				String wardCode = rs.getString(3);
				if (wardCode != null) {
					wards.add(new Ward(wardCode, rs.getString(4), provinceCode));
				}
			} while (rs.next());
			return new Snapshot<>(wards, sourceVersion, clock.instant());
		}, provinceCode));
		store(CACHE_PREFIX + snapshot.sourceVersion() + ":provinces:" + provinceCode + ":wards", snapshot.items());
		return snapshot;
	}

	private String currentVersion() {
		String version = read(() -> jdbc.query("""
				select version from region_dataset order by loaded_at desc limit 1
				""", rs -> rs.next() ? rs.getString(1) : null));
		if (version == null) {
			throw unavailable();
		}
		return version;
	}

	private <T> T cached(String key, TypeReference<T> type) {
		if (!cacheEnabled) {
			return null;
		}
		try {
			String value = redis.opsForValue().get(key);
			return value == null ? null : json.readValue(value, type);
		}
		catch (DataAccessException | JacksonException ex) {
			return null;
		}
	}

	private void store(String key, Object value) {
		if (!cacheEnabled) {
			return;
		}
		try {
			redis.opsForValue().set(key, json.writeValueAsString(value), CACHE_TTL);
		}
		catch (DataAccessException | JacksonException ignored) {
			// Redis is an optional optimization; the authoritative database read already succeeded.
		}
	}

	/** Passes only if the seed confirms the ward belongs to the province. */
	public void requireWardInProvince(String provinceCode, String wardCode) {
		requireNames(provinceCode, wardCode);
	}

	/** Display names, or empty when the seed cannot be read: listing addresses must not fail because of it. */
	public Optional<Names> names(String provinceCode, String wardCode) {
		try {
			return Optional.of(lookUpNames(provinceCode, wardCode));
		}
		catch (ApiException ex) {
			return Optional.empty();
		}
	}

	/**
	 * Both names for an address that must be complete (an order keeps them): 503 if the seed cannot be read, 422
	 * {@code INVALID_REGION} if the province is unknown or the ward is not in it.
	 */
	public Names requireNames(String provinceCode, String wardCode) {
		Names names = lookUpNames(provinceCode, wardCode);
		if (names.provinceName() == null) {
			throw ApiException.forField(ErrorCode.INVALID_REGION, "provinceCode", "UNKNOWN_PROVINCE");
		}
		if (names.wardName() == null) {
			throw ApiException.forField(ErrorCode.INVALID_REGION, "wardCode", "NOT_IN_PROVINCE");
		}
		return names;
	}

	private Names lookUpNames(String provinceCode, String wardCode) {
		Names names = read(() -> jdbc.query("""
				select p.name, w.name
				from (select version from region_dataset order by loaded_at desc limit 1) dataset
				left join region_provinces p on p.province_code = ?
				left join region_wards w on w.province_code = p.province_code and w.ward_code = ?
				""", rs -> rs.next() ? new Names(rs.getString(1), rs.getString(2)) : null, provinceCode, wardCode));
		if (names == null) {
			throw unavailable();
		}
		return names;
	}

	private static <T> T read(java.util.function.Supplier<T> query) {
		try {
			return query.get();
		}
		catch (DataAccessException ex) {
			throw unavailable();
		}
	}

	private static ApiException unavailable() {
		return new ApiException(ErrorCode.REGION_SOURCE_UNAVAILABLE);
	}

	public record Snapshot<T>(T items, String sourceVersion, Instant fetchedAt) {

		public Meta meta() {
			return new Meta(sourceVersion, fetchedAt);
		}

	}

	public record Meta(String sourceVersion, Instant fetchedAt) {
	}

	public record Names(String provinceName, String wardName) {
	}

}
