-- 同人录「订阅更新」功能：订阅者表（服务器酱渠道）
-- 访客填自己的服务器酱 SendKey 订阅；新专辑发布时我们直接推一条到访客的设备。
-- 双确认：先落一条待确认记录（status='0'），访客点推送里的确认链接后才变成 '1'
-- token 同时是确认令牌与退订令牌：每条通知推送里都带退订链接
-- 需在 MySQL 手工执行（web 与 tool 模块共用同一个库）
CREATE TABLE IF NOT EXISTS m_subscriber (
  id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  key_uid     VARCHAR(32)  NOT NULL COMMENT 'SendKey 里的账号 uid（sctp<uid>t… / scx-<uid>-…）',
  key_hash    CHAR(64)     NOT NULL COMMENT 'SendKey 的 SHA-256 指纹（唯一键，用于幂等去重）',
  key_cipher  VARCHAR(512) NOT NULL COMMENT 'AES-GCM 加密后的 SendKey（base64：iv || 密文 || tag）',
  key_mask    VARCHAR(64)  NOT NULL COMMENT '掩码后的 SendKey，只用于展示与日志',
  status      VARCHAR(1)   NOT NULL DEFAULT '0' COMMENT '1=订阅中，0=待确认或已退订',
  token       VARCHAR(64)  NOT NULL COMMENT '确认 / 退订令牌',
  created_at  DATETIME     DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  updated_at  DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_subscriber_key_hash (key_hash),
  KEY idx_subscriber_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='同人录订阅者（服务器酱推送）';
