package info.tongrenlu.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 订阅者（m_subscriber，服务器酱渠道）。
 *
 * <p>访客留下<b>自己的服务器酱 SendKey</b>，新专辑发布时我们直接往他的设备推一条通知。
 *
 * <p>订阅走<b>双确认</b>：先落一条待确认记录（status='0'），并立刻推一条带确认链接的消息，
 * 访客点完链接才真正生效（status='1'）——这样公开接口不会变成「随便拿别人的 key 推消息」的后门。
 *
 * <p>SendKey 属于访客的凭证，库里<b>只存密文</b>（{@code key_cipher}，AES-GCM），
 * 去重用确定性指纹 {@code key_hash}，展示与日志一律用 {@code key_mask}。
 *
 * <p>token 同时充当<b>确认令牌</b>与<b>退订令牌</b>：每条通知推送里都带退订链接。
 */
@TableName(value = "m_subscriber")
@Data
public class SubscriberBean {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /** SendKey 里的账号 uid（sctp<uid>t… / scx-<uid>-…） */
    @TableField(value = "key_uid")
    private String keyUid;

    /** SendKey 的 SHA-256 指纹（唯一键） */
    @TableField(value = "key_hash")
    private String keyHash;

    /** AES-GCM 加密后的 SendKey */
    @TableField(value = "key_cipher")
    private String keyCipher;

    /** 掩码后的 SendKey，仅用于展示与日志 */
    @TableField(value = "key_mask")
    private String keyMask;

    /** 状态：'1'=订阅中，'0'=待确认或已退订 */
    @TableField(value = "status")
    private String status;

    /** 确认 / 退订令牌 */
    @TableField(value = "token")
    private String token;

    @TableField(value = "created_at")
    private Date createdAt;

    @TableField(value = "updated_at")
    private Date updatedAt;
}
