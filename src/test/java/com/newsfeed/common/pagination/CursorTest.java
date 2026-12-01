package com.newsfeed.common.pagination;

import com.newsfeed.common.error.ApiException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CursorTest {

    @Test
    void 인코딩한_커서는_그대로_디코딩된다() {
        Cursor cursor = new Cursor(1_783_414_262_636L, 42L);
        assertThat(Cursor.decode(cursor.encode())).isEqualTo(cursor);
    }

    @Test
    void 비어_있으면_첫_페이지다() {
        assertThat(Cursor.decode(null)).isNull();
        assertThat(Cursor.decode("")).isNull();
    }

    @Test
    void 형식이_틀리면_400_오류다() {
        for (String bad : new String[]{"123", "abc_1", "1_2_3", "1_"}) {
            assertThatThrownBy(() -> Cursor.decode(bad))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("INVALID_CURSOR"));
        }
    }

    @Test
    void 같은_작성시각이면_id가_작은_항목이_다음_페이지다() {
        Cursor cursor = new Cursor(1000L, 50L);

        assertThat(cursor.isFollowedBy(999L, 99L)).isTrue();   // 더 오래됨
        assertThat(cursor.isFollowedBy(1000L, 49L)).isTrue();  // 같은 밀리초, id가 작음
        assertThat(cursor.isFollowedBy(1000L, 50L)).isFalse(); // 커서 자신
        assertThat(cursor.isFollowedBy(1000L, 51L)).isFalse(); // 같은 밀리초, 이미 본 쪽
        assertThat(cursor.isFollowedBy(1001L, 1L)).isFalse();  // 더 최신
    }
}
