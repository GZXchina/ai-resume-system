-- ============================================================
-- 迁移脚本 v2.0：学生端自定义 API 配置
-- 执行：mysql -u root -p --default-character-set=utf8mb4 < migration-v2.0-custom-api.sql
-- 说明：
--   1) 新建 user_api_config 表，保存学生配置的自定义 API（请求头/参数/请求体/分组/标签）；
--   2) 应用启动时也会自动 CREATE TABLE IF NOT EXISTS，本脚本用于显式初始化与检查；
--   3) 脚本幂等，可重复执行，不修改任何既有表与数据。
-- ============================================================
-- 选中业务库
USE ai_resume;
-- 统一字符集：默认分组名含中文，必须用 utf8mb4
SET NAMES utf8mb4;

-- 建自定义 API 配置表：JSON 类字段统一用 TEXT 存原文，长度不受 VARCHAR 限制
CREATE TABLE IF NOT EXISTS user_api_config (
  id           BIGINT AUTO_INCREMENT PRIMARY KEY,               -- 主键，自增
  user_id      BIGINT       NOT NULL,                           -- 归属用户，接口控制台按人隔离
  name         VARCHAR(60)  NOT NULL,                           -- 配置名称，列表展示用
  method       VARCHAR(10)  NOT NULL DEFAULT 'GET',              -- HTTP 方法，默认 GET
  url          VARCHAR(500) NOT NULL,                           -- 请求地址，支持 ${变量} 占位符
  headers_json TEXT         NULL,                               -- 请求头 JSON 数组原文
  params_json  TEXT         NULL,                               -- 查询参数 JSON 数组原文
  body_type    VARCHAR(20)  NOT NULL DEFAULT 'none',             -- 请求体类型：none/json/form/raw
  body_json    TEXT         NULL,                               -- 请求体模板原文
  group_name   VARCHAR(40)  NOT NULL DEFAULT '默认分组',           -- 分组名，侧栏按组归类
  tags         VARCHAR(200) NOT NULL DEFAULT '',                 -- 标签串，逗号分隔
  timeout_ms   INT          NOT NULL DEFAULT 15000,              -- 超时毫秒数，默认 15 秒
  retries      INT          NOT NULL DEFAULT 0,                  -- 失败重试次数，默认不重试
  enabled      TINYINT      NOT NULL DEFAULT 1,                  -- 是否启用：1 启用 / 0 停用
  created_at   DATETIME     NOT NULL,                            -- 创建时间
  updated_at   DATETIME     NOT NULL,                            -- 最后修改时间
  KEY idx_uac_user (user_id),                                    -- 按用户查配置的常用索引
  CONSTRAINT fk_uac_user FOREIGN KEY (user_id) REFERENCES sys_user (id) ON DELETE CASCADE  -- 用户删则配置一并清理
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 校验 1：应返回 1
-- 确认表已建立
SELECT COUNT(*) AS user_api_config_exists
FROM information_schema.tables
WHERE table_schema = DATABASE() AND table_name = 'user_api_config';

-- 校验 2：应返回 15（字段数）
-- 统计列数，核对是否与当前版本的实体字段一一对应（后续版本加字段后该数值会变大）
SELECT COUNT(*) AS column_count
FROM information_schema.columns
WHERE table_schema = DATABASE() AND table_name = 'user_api_config';

-- 校验 3：查看当前配置数量（新库为 0）
SELECT COUNT(*) AS total_configs FROM user_api_config;
