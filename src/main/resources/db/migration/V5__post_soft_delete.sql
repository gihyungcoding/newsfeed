-- 글 삭제는 표시만 한다(soft delete). 물리 삭제하면 좋아요·답글(FK)까지 함께 지워야 해서 인기 글일수록
-- 무거운 트랜잭션이 되고, 이미 퍼진 사본(피드 캐시 등)을 판정할 근거도 사라진다.
ALTER TABLE posts ADD COLUMN deleted_at TIMESTAMP(3) NULL;
