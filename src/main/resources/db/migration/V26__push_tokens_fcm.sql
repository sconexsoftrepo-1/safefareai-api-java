-- Push notifications through Firebase Cloud Messaging (FCM HTTP v1).
-- 1. push_tokens.token grows to varchar(4096): FCM registration tokens can be up to about 4 KB. A unique index
--    cannot cover a key that long (900/1700 byte limit), so uniqueness moves to a persisted SHA-256 of the token.
-- 2. push_tokens.app: which mobile app registered the token, ADMIN (SafeFare Admin) or DRIVER (SafeFare Driver).
--    Alerts go to ADMIN tokens, a driver's notifications to DRIVER tokens. Existing rows are filled from the role.
-- 3. Index on tenant_id.

IF EXISTS (SELECT 1 FROM sys.key_constraints WHERE name = N'uq_push_token' AND parent_object_id = OBJECT_ID(N'dbo.push_tokens'))
    ALTER TABLE dbo.push_tokens DROP CONSTRAINT uq_push_token;
GO

ALTER TABLE dbo.push_tokens ALTER COLUMN token varchar(4096) NOT NULL;
GO

IF COL_LENGTH(N'dbo.push_tokens', N'token_hash') IS NULL
    ALTER TABLE dbo.push_tokens ADD token_hash AS CAST(HASHBYTES('SHA2_256', token) AS binary(32)) PERSISTED;
GO

IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'uq_push_token_hash' AND object_id = OBJECT_ID(N'dbo.push_tokens'))
    CREATE UNIQUE INDEX uq_push_token_hash ON dbo.push_tokens (token_hash);
GO

IF COL_LENGTH(N'dbo.push_tokens', N'app') IS NULL
    ALTER TABLE dbo.push_tokens ADD app varchar(10) NULL
        CONSTRAINT ck_push_app CHECK (app IN ('ADMIN', 'DRIVER'));
GO

UPDATE p SET app = CASE WHEN r.code = 'DRIVER'
                          OR EXISTS (SELECT 1 FROM dbo.drivers d
                                     WHERE d.tenant_id = p.tenant_id AND d.user_id = p.user_id AND d.deleted_at IS NULL)
                        THEN 'DRIVER' ELSE 'ADMIN' END
  FROM dbo.push_tokens p
  JOIN dbo.users u ON u.id = p.user_id
  LEFT JOIN dbo.roles r ON r.role_id = u.role_id
 WHERE p.app IS NULL;
GO

IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'ix_push_tenant' AND object_id = OBJECT_ID(N'dbo.push_tokens'))
    CREATE INDEX ix_push_tenant ON dbo.push_tokens (tenant_id);
GO
