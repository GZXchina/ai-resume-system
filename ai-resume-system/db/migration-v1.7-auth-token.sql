-- ============================================================
-- 迁移脚本 v1.7：登录凭证持久化（auth_token）
-- 适用：已按 v1.6 初始化的 ai_resume 库，无需重建
-- 执行：mysql -u root -p --default-character-set=utf8mb4 < migration-v1.7-auth-token.sql
-- 说明：
--   1) 应用启动时会自动执行 CREATE TABLE IF NOT EXISTS，本脚本用于手工部署或提前建表；
--   2) 本脚本可重复执行（IF NOT EXISTS + 索引已存在时忽略报错）；
--   3) 外键指向 sys_user(id)，删除用户自动级联清理凭证。
-- ============================================================
-- 选中业务库，确保建表落在 ai_resume 而不是默认库
USE ai_resume;
-- 统一字符集，避免中文与特殊字符乱码
SET NAMES utf8mb4;

-- 建登录凭证表：IF NOT EXISTS 保证应用已自动建表时本脚本不报错
CREATE TABLE IF NOT EXISTS auth_token (
  token        VARCHAR(64) NOT NULL,                            -- 令牌随机串，同时作主键供 X-Token 等值查找
  user_id      BIGINT      NOT NULL,                            -- 归属用户；禁用账号时按此列批量删除令牌
  created_at   DATETIME    NOT NULL,                            -- 签发时间
  expires_at   DATETIME    NOT NULL,                            -- 过期时间，每次命中后按滑动窗口顺延
  last_seen_at DATETIME    NOT NULL,                            -- 最近使用时间，仅用于排障
  PRIMARY KEY (token),                                          -- 令牌即主键，登录校验走主键查询
  KEY idx_token_user (user_id),                                 -- 按用户批量清理令牌
  KEY idx_token_expires (expires_at),                           -- 按过期时间清理，避免全表扫描
  CONSTRAINT fk_token_user FOREIGN KEY (user_id) REFERENCES sys_user (id) ON DELETE CASCADE  -- 用户删则凭证级联清理
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;  -- 排序规则与库内其他表一致，避免比较时隐式转换

-- 校验：应返回 1
-- 查 information_schema 确认表已建立；DATABASE() 取当前库，避免误判其他库的同名表
SELECT COUNT(*) AS auth_token_table_exists
FROM information_schema.tables
WHERE table_schema = DATABASE() AND table_name = 'auth_token';
