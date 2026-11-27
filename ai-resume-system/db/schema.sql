-- ============================================================
-- AI 简历优化系统 · 数据库结构（MySQL 5.5.15）
-- 执行：mysql -u root -p --default-character-set=utf8mb4 < schema.sql
-- 说明：
--   1) 本机实际为 MySQL 5.5，不支持 CHECK（会解析但忽略）与生成列，
--      因此枚举/范围校验使用 BEFORE INSERT/UPDATE 触发器实现；
--   2) 外键使用 InnoDB 原生约束；删除用户/简历/岗位默认拒绝，避免历史任务被误删；
--   3) resume_version.resume_id 级联删除，子模块表随简历级联删除。
-- ============================================================

-- 创建业务库：utf8mb4 保证中文与 emoji 均可写入；IF NOT EXISTS 让脚本可重复执行
CREATE DATABASE IF NOT EXISTS ai_resume DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
-- 切换到刚创建的库，后续所有 DDL 都落在这里
USE ai_resume;
-- 设置本次会话的字符集，避免客户端与服务端编码不一致导致中文乱码
SET NAMES utf8mb4;

-- 重建时临时关闭外键检查（仅建表脚本使用）
SET FOREIGN_KEY_CHECKS = 0;
-- 逐个删除旧触发器：触发器名在库内唯一，先删才能重建，保证脚本幂等
DROP TRIGGER IF EXISTS trg_user_bi;
DROP TRIGGER IF EXISTS trg_user_bu;
DROP TRIGGER IF EXISTS trg_resume_bi;
DROP TRIGGER IF EXISTS trg_resume_bu;
DROP TRIGGER IF EXISTS trg_task_bi;
DROP TRIGGER IF EXISTS trg_task_bu;
-- 按「先子表后主表」的顺序删表，避免遗留外键指向已删除的表
DROP TABLE IF EXISTS auth_token;
DROP TABLE IF EXISTS sys_config;
DROP TABLE IF EXISTS user_api_config;
DROP TABLE IF EXISTS resume_version;
DROP TABLE IF EXISTS analysis_task;
DROP TABLE IF EXISTS resume_skill;
DROP TABLE IF EXISTS resume_project;
DROP TABLE IF EXISTS resume_education;
DROP TABLE IF EXISTS resume;
DROP TABLE IF EXISTS job;
DROP TABLE IF EXISTS sys_user;
-- 表结构重建完毕，恢复外键检查
SET FOREIGN_KEY_CHECKS = 1;

-- ------------------------------------------------------------
-- 用户表：学生与管理端账号共用一张表，靠 role 区分权限
-- password_hash 存 PBKDF2 结果（含盐与迭代次数），不存明文
-- ------------------------------------------------------------
CREATE TABLE sys_user (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,            -- 主键，自增；被简历/岗位/任务表外键引用
  account       VARCHAR(50)  NOT NULL,                         -- 登录账号（学号/工号），全局唯一
  password_hash VARCHAR(255) NOT NULL,                         -- 口令摘要（含盐），校验在 Java 侧完成
  name          VARCHAR(50)  NOT NULL,                         -- 展示姓名，列表与界面上显示
  role          VARCHAR(20)  NOT NULL DEFAULT 'STUDENT',        -- 角色：STUDENT 学生 / ADMIN 管理员，由触发器校验
  status        VARCHAR(20)  NOT NULL DEFAULT 'ACTIVE',         -- 状态：ACTIVE 可登录 / DISABLED 已禁用，由触发器校验
  created_at    DATETIME     NOT NULL,                          -- 注册时间，任务列表按此排序展示
  UNIQUE KEY uk_user_account (account)                          -- 唯一索引：从数据库层面兜住账号重复注册
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;                        -- InnoDB 支持事务与外键，字符集与库保持一致

-- 登录凭证持久化（v1.7）：服务重启后仍有效；账号被禁用时按 user_id 批量删除
-- expires_at 为滑动过期时间（默认 12 小时），last_seen_at 仅用于展示与排障
CREATE TABLE auth_token (
  token        VARCHAR(64) NOT NULL,                            -- 令牌原文（随机串），同时作为主键供 X-Token 精确查找
  user_id      BIGINT      NOT NULL,                            -- 归属用户；禁用账号时按此列批量清理令牌
  created_at   DATETIME    NOT NULL,                            -- 首次登录签发时间
  expires_at   DATETIME    NOT NULL,                            -- 过期时间，每次访问命中后按滑动窗口顺延
  last_seen_at DATETIME    NOT NULL,                            -- 最近一次使用时间，仅用于排障展示
  PRIMARY KEY (token),                                          -- 主键即令牌，登录校验走主键等值查询
  KEY idx_token_user (user_id),                                 -- 辅助索引：按用户批量删除/统计令牌
  KEY idx_token_expires (expires_at),                           -- 辅助索引：定时清理过期令牌时避免全表扫描
  CONSTRAINT fk_token_user FOREIGN KEY (user_id) REFERENCES sys_user (id) ON DELETE CASCADE  -- 用户被删则令牌自动失效
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 系统级配置（v1.7）：键值对，当前用于保存管理端选择的 AI 模型（ai.model）
CREATE TABLE sys_config (
  config_key   VARCHAR(64)  NOT NULL,                           -- 配置项名称，如 ai.model / ai.vendor
  config_value VARCHAR(500) NOT NULL,                           -- 配置项取值；长度按「厂商:模型」串预留
  updated_at   DATETIME     NOT NULL,                           -- 最后修改时间，便于排查配置变更
  PRIMARY KEY (config_key)                                      -- 键即主键，读取时按键等值命中
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ------------------------------------------------------------
-- 简历主表：一条记录代表「某用户的一份简历」
-- version/completeness 由业务侧计算后写回，触发器兜住取值范围
-- ------------------------------------------------------------
CREATE TABLE resume (
  id           BIGINT AUTO_INCREMENT PRIMARY KEY,               -- 主键；教育/项目/技能/版本表通过 resume_id 挂靠
  user_id      BIGINT       NOT NULL,                           -- 归属用户，数据隔离的过滤条件
  name         VARCHAR(50)  NOT NULL,                           -- 简历名称（用户自拟，如「Java 后端版」）
  person_name  VARCHAR(20)  NOT NULL,                           -- 求职者姓名，写进导出的简历正文
  target       VARCHAR(50)  NOT NULL,                           -- 目标岗位方向，规则引擎匹配关键词时使用
  phone        VARCHAR(20)  NULL,                               -- 联系电话，可空；完整度计算时作为加分项
  email        VARCHAR(60)  NULL,                               -- 邮箱，可空；导出与投递时的联系信息
  summary      TEXT         NULL,                               -- 个人简介（自我评价），长度不受 VARCHAR 限制
  version      INT          NOT NULL DEFAULT 1,                 -- 当前版本号，每次「应用优化建议」后 +1
  completeness INT          NOT NULL DEFAULT 0,                 -- 完整度百分比 0-100，由字段填充情况算出
  created_at   DATETIME     NOT NULL,                           -- 创建时间，列表默认排序字段
  updated_at   DATETIME     NOT NULL,                           -- 最后修改时间，用于「最近编辑」提示
  KEY idx_resume_user (user_id),                                -- 按用户查简历的常用路径
  CONSTRAINT fk_resume_user FOREIGN KEY (user_id) REFERENCES sys_user (id)  -- 不写级联：有简历的用户禁止直接删除
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 教育经历：一份简历可有多条，按 sort_no 保序展示
CREATE TABLE resume_education (
  id        BIGINT AUTO_INCREMENT PRIMARY KEY,                  -- 主键，供单条编辑/删除
  resume_id BIGINT      NOT NULL,                               -- 所属简历
  school    VARCHAR(80) NULL,                                   -- 学校名称
  major     VARCHAR(80) NULL,                                   -- 专业
  degree    VARCHAR(20) NULL,                                   -- 学历层次（专科/本科/硕士等）
  period    VARCHAR(40) NULL,                                   -- 起止时间，直接存展示文本（如 2020.09-2024.06）
  gpa       VARCHAR(20) NULL,                                   -- 绩点/成绩，存字符串以兼容「3.8/4.0」等写法
  sort_no   INT         NOT NULL DEFAULT 0,                     -- 前端拖拽排序后的序号，越小越靠前
  KEY idx_edu_resume (resume_id),                               -- 按简历聚簇查询教育经历
  CONSTRAINT fk_edu_resume FOREIGN KEY (resume_id) REFERENCES resume (id) ON DELETE CASCADE  -- 简历删则子表随之删除
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 项目经历：与教育经历同构，description 放项目描述/职责/成果
CREATE TABLE resume_project (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,                -- 主键，供单条编辑/删除
  resume_id   BIGINT       NOT NULL,                            -- 所属简历
  title       VARCHAR(80)  NULL,                                -- 项目名称
  role        VARCHAR(40)  NULL,                                -- 担任角色（如「后端开发」）
  period      VARCHAR(40)  NULL,                                -- 起止时间，展示用文本
  description TEXT         NULL,                                -- 项目描述/技术栈/个人贡献，可较长
  sort_no     INT          NOT NULL DEFAULT 0,                  -- 排序序号，控制导出顺序
  KEY idx_project_resume (resume_id),                           -- 按简历查项目经历
  CONSTRAINT fk_project_resume FOREIGN KEY (resume_id) REFERENCES resume (id) ON DELETE CASCADE  -- 简历删则项目随之删除
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 技能标签：按「简历 + 技能名」唯一，避免同一简历内技能重复
CREATE TABLE resume_skill (
  id        BIGINT AUTO_INCREMENT PRIMARY KEY,                  -- 主键
  resume_id BIGINT       NOT NULL,                              -- 所属简历
  skill     VARCHAR(50)  NOT NULL,                              -- 技能名称（如 Java、MySQL）
  sort_no   INT          NOT NULL DEFAULT 0,                    -- 排序序号，与表单顺序一致
  KEY idx_skill_resume (resume_id),                             -- 按简历查技能
  UNIQUE KEY uk_resume_skill (resume_id, skill),                 -- 联合唯一：同一简历不允许出现重复技能
  CONSTRAINT fk_skill_resume FOREIGN KEY (resume_id) REFERENCES resume (id) ON DELETE CASCADE  -- 简历删则技能随之删除
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ------------------------------------------------------------
-- 目标岗位表：学生录入目标岗位 JD，分析任务据此计算匹配度
-- ------------------------------------------------------------
CREATE TABLE job (
  id         BIGINT AUTO_INCREMENT PRIMARY KEY,                 -- 主键，被 analysis_task.job_id 引用
  user_id    BIGINT       NOT NULL,                             -- 归属用户，保证岗位库按人隔离
  title      VARCHAR(50)  NOT NULL,                             -- 岗位名称
  company    VARCHAR(50)  NOT NULL,                             -- 公司名称
  jd         TEXT         NOT NULL,                             -- 岗位描述原文，规则引擎从中抽取关键词
  keywords   VARCHAR(500) NULL,                                 -- 人工维护的关键词（逗号分隔），优先于自动抽取
  created_at DATETIME     NOT NULL,                             -- 创建时间
  updated_at DATETIME     NOT NULL,                             -- 最后修改时间
  KEY idx_job_user (user_id),                                   -- 按用户查岗位
  CONSTRAINT fk_job_user FOREIGN KEY (user_id) REFERENCES sys_user (id)  -- 不级联：被任务引用的岗位禁止删除
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 学生自定义 API 配置（v2.0）：headers/params 以 JSON 文本存储，tags 为逗号分隔
-- v2.6：extra_json 保存模型 API 扩展信息（API 格式、模型 ID、上下文窗口、工具轮数、图片输入等）
CREATE TABLE user_api_config (
  id           BIGINT AUTO_INCREMENT PRIMARY KEY,               -- 主键
  user_id      BIGINT       NOT NULL,                           -- 归属用户，接口控制台按人展示
  name         VARCHAR(60)  NOT NULL,                           -- 配置名称（自定义，便于识别）
  method       VARCHAR(10)  NOT NULL DEFAULT 'GET',              -- HTTP 方法，取值 GET/POST/PUT/DELETE 等
  url          VARCHAR(500) NOT NULL,                           -- 请求地址，支持 ${变量} 占位符替换
  headers_json TEXT         NULL,                               -- 请求头 JSON 数组文本（键值对列表）
  params_json  TEXT         NULL,                               -- 查询参数 JSON 数组文本
  extra_json   TEXT         NULL,                               -- 模型扩展信息 JSON（API 格式/模型 ID/上下文窗口等）
  body_type    VARCHAR(20)  NOT NULL DEFAULT 'none',             -- 请求体类型：none / json / form / raw
  body_json    TEXT         NULL,                               -- 请求体模板文本，变量在发送前替换
  group_name   VARCHAR(40)  NOT NULL DEFAULT '默认分组',           -- 分组名，侧边栏按组归类
  tags         VARCHAR(200) NOT NULL DEFAULT '',                 -- 标签串，逗号分隔，用于检索过滤
  timeout_ms   INT          NOT NULL DEFAULT 15000,              -- 超时毫秒数，避免慢接口拖死线程
  retries      INT          NOT NULL DEFAULT 0,                  -- 失败重试次数
  enabled      TINYINT      NOT NULL DEFAULT 1,                  -- 是否启用：1 启用 / 0 停用（列表置灰）
  created_at   DATETIME     NOT NULL,                            -- 创建时间
  updated_at   DATETIME     NOT NULL,                            -- 最后修改时间
  KEY idx_uac_user (user_id),                                   -- 按用户查配置
  CONSTRAINT fk_uac_user FOREIGN KEY (user_id) REFERENCES sys_user (id) ON DELETE CASCADE  -- 用户删则其配置一并清理
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ------------------------------------------------------------
-- 分析任务表：一次「简历 vs 岗位」的匹配分析
-- id 用 40 位字符串（UUID），由应用侧生成，便于前端路由直接使用
-- ------------------------------------------------------------
CREATE TABLE analysis_task (
  id                 VARCHAR(40)  PRIMARY KEY,                   -- 任务 ID（UUID），主键兼前端跳转参数
  user_id            BIGINT       NOT NULL,                      -- 发起人，任务列表按此过滤
  resume_id          BIGINT       NOT NULL,                      -- 被分析的简历
  job_id             BIGINT       NOT NULL,                      -- 目标岗位
  resume_name        VARCHAR(80)  NULL,                          -- 简历名快照：简历改名后历史任务仍显示原名
  job_title          VARCHAR(120) NULL,                          -- 岗位名快照：同上，保留任务发生时的岗位标题
  status             VARCHAR(20)  NOT NULL,                      -- 任务状态：RUNNING 运行中 / SUCCESS 成功 / FAILED 失败
  mode               VARCHAR(10)  NOT NULL,                      -- 分析模式：AI 大模型 / RULE 本地规则
  model              VARCHAR(80)  NULL,                          -- 本次实际使用的模型标识，便于回溯效果
  score              INT          NULL,                          -- 综合匹配分 0-100，未完成时为空
  duration           DECIMAL(6,1) NOT NULL DEFAULT 0,            -- 耗时（秒，保留 1 位小数），用于性能观察
  missing_keywords   TEXT         NULL,                          -- 缺失关键词，通常以逗号或换行分隔
  suggestions_json   LONGTEXT     NULL,                          -- 优化建议 JSON 数组原文，前端解析渲染
  reason             VARCHAR(500) NULL,                          -- 失败原因/降级说明，展示在任务详情
  feedback_type      VARCHAR(20)  NULL,                          -- 用户反馈：USEFUL 有用 / USELESS 无用
  feedback_note      VARCHAR(200) NULL,                          -- 反馈附言
  feedback_at        DATETIME     NULL,                          -- 反馈提交时间
  demo_fail          TINYINT      NOT NULL DEFAULT 0,            -- 演示标记：1 表示该任务为演示用失败样例
  created_at         DATETIME     NOT NULL,                      -- 创建时间
  updated_at         DATETIME     NOT NULL,                      -- 状态变更时间，轮询时据此判断是否有更新
  KEY idx_task_user_created (user_id, created_at),               -- 联合索引：用户维度按时间倒序分页的主路径
  KEY idx_task_resume (resume_id),                               -- 按简历查历史分析
  KEY idx_task_job (job_id),                                     -- 按岗位查历史分析
  KEY idx_task_status (status),                                  -- 按状态统计/筛选（如运行中任务）
  CONSTRAINT fk_task_user FOREIGN KEY (user_id) REFERENCES sys_user (id),   -- 不级联：保留历史任务
  CONSTRAINT fk_task_resume FOREIGN KEY (resume_id) REFERENCES resume (id), -- 不级联：被引用的简历禁止删除
  CONSTRAINT fk_task_job FOREIGN KEY (job_id) REFERENCES job (id)           -- 不级联：被引用的岗位禁止删除
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ------------------------------------------------------------
-- 简历版本表：每次应用 AI 建议前存档一份快照，支持版本对比与回滚
-- snapshot_json 存整份简历（含教育/项目/技能）的 JSON 文本
-- ------------------------------------------------------------
CREATE TABLE resume_version (
  id             VARCHAR(40)  PRIMARY KEY,                      -- 版本 ID（UUID）
  resume_id      BIGINT       NOT NULL,                         -- 所属简历
  version        INT          NOT NULL,                         -- 版本号，与 resume.version 对应
  source_task_id VARCHAR(40)  NULL,                             -- 来源任务 ID：标识该版本由哪次 AI 优化产生
  note           VARCHAR(200) NOT NULL,                         -- 版本备注（如「AI 优化后」）
  snapshot_json  LONGTEXT     NOT NULL,                         -- 整份简历快照 JSON，回滚/对比的唯一数据源
  created_at     DATETIME     NOT NULL,                         -- 存档时间
  UNIQUE KEY uk_resume_version (resume_id, version),             -- 联合唯一：同一简历的版本号不可重复
  CONSTRAINT fk_version_resume FOREIGN KEY (resume_id) REFERENCES resume (id) ON DELETE CASCADE  -- 简历删则版本历史一并删除
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ------------------------------------------------------------
-- MySQL 5.5 不支持 CHECK：用触发器校验枚举与范围
-- 注意：脚本需通过 mysql 客户端整体执行，DELIMITER 才能生效
-- ------------------------------------------------------------
-- 临时把语句结束符改为 $$，使触发器内部的分号不被提前截断（DELIMITER 行不能带行尾注释）
DELIMITER $$

-- 用户新增前校验：角色与状态只允许约定的枚举值，非法值直接报错阻断
CREATE TRIGGER trg_user_bi BEFORE INSERT ON sys_user FOR EACH ROW
BEGIN
  IF NEW.role NOT IN ('STUDENT', 'ADMIN') THEN                   -- NEW 代表即将写入的整行数据
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'sys_user.role must be STUDENT or ADMIN';  -- 抛出自定义错误终止插入
  END IF;
  IF NEW.status NOT IN ('ACTIVE', 'DISABLED') THEN                -- 状态同样限定为两种
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'sys_user.status must be ACTIVE or DISABLED';
  END IF;
END$$                                                            -- 触发器体以 $$ 结束

-- 用户更新前校验：与插入逻辑一致，防止 UPDATE 绕过约束
CREATE TRIGGER trg_user_bu BEFORE UPDATE ON sys_user FOR EACH ROW
BEGIN
  IF NEW.role NOT IN ('STUDENT', 'ADMIN') THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'sys_user.role must be STUDENT or ADMIN';
  END IF;
  IF NEW.status NOT IN ('ACTIVE', 'DISABLED') THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'sys_user.status must be ACTIVE or DISABLED';
  END IF;
END$$

-- 简历新增前校验：完整度必须落在 0-100，版本号从 1 开始
CREATE TRIGGER trg_resume_bi BEFORE INSERT ON resume FOR EACH ROW
BEGIN
  IF NEW.completeness < 0 OR NEW.completeness > 100 THEN          -- 完整度是百分比，越界说明计算逻辑有误
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'resume.completeness must be between 0 and 100';
  END IF;
  IF NEW.version < 1 THEN                                        -- 版本号最小为 1，0 或负数无业务含义
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'resume.version must be >= 1';
  END IF;
END$$

-- 简历更新前校验：同上，重点拦住「应用建议后回写」的越界值
CREATE TRIGGER trg_resume_bu BEFORE UPDATE ON resume FOR EACH ROW
BEGIN
  IF NEW.completeness < 0 OR NEW.completeness > 100 THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'resume.completeness must be between 0 and 100';
  END IF;
  IF NEW.version < 1 THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'resume.version must be >= 1';
  END IF;
END$$

-- 任务新增前校验：状态、模式、反馈类型三项枚举
CREATE TRIGGER trg_task_bi BEFORE INSERT ON analysis_task FOR EACH ROW
BEGIN
  IF NEW.status NOT IN ('RUNNING', 'SUCCESS', 'FAILED') THEN      -- 任务生命周期只有这三种状态
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'analysis_task.status invalid';
  END IF;
  IF NEW.mode NOT IN ('AI', 'RULE') THEN                          -- 分析模式仅 AI 与本地规则
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'analysis_task.mode invalid';
  END IF;
  IF NEW.feedback_type IS NOT NULL AND NEW.feedback_type NOT IN ('USEFUL', 'USELESS') THEN  -- 允许为空，非空时必须是两种取值之一
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'analysis_task.feedback_type invalid';
  END IF;
END$$

-- 任务更新前校验：状态流转（RUNNING→SUCCESS/FAILED）与反馈回填都走这里
CREATE TRIGGER trg_task_bu BEFORE UPDATE ON analysis_task FOR EACH ROW
BEGIN
  IF NEW.status NOT IN ('RUNNING', 'SUCCESS', 'FAILED') THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'analysis_task.status invalid';
  END IF;
  IF NEW.mode NOT IN ('AI', 'RULE') THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'analysis_task.mode invalid';
  END IF;
  IF NEW.feedback_type IS NOT NULL AND NEW.feedback_type NOT IN ('USEFUL', 'USELESS') THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'analysis_task.feedback_type invalid';
  END IF;
END$$

-- 恢复默认语句结束符，后续语句照常用分号
DELIMITER ;
