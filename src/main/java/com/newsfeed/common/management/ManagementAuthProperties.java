package com.newsfeed.common.management;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 관리 포트 계정의 비밀번호. 값은 {@code {bcrypt}$2a$...}처럼 인코더 표시가 붙은 형식이다 — 설정에 평문을 두지 않는다.
 * 비어 있으면 그 계정을 만들지 않는다. 그 계정이 필요한 엔드포인트는 아무도 부를 수 없게 닫힌다.
 *
 * @param monitorPassword  지표 수집기(prometheus, metrics, info)
 * @param operatorPassword 운영자 — DLT 조회·재처리 등 나머지 전부
 */
@ConfigurationProperties("newsfeed.management.auth")
public record ManagementAuthProperties(String monitorPassword, String operatorPassword) {
}
