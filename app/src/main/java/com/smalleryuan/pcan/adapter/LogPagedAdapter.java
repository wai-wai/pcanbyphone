package com.smalleryuan.pcan.adapter;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.paging.PagingDataAdapter;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;

import com.smalleryuan.pcan.R;
import com.smalleryuan.pcan.entity.LogRecordEntity;

public class LogPagedAdapter extends PagingDataAdapter<LogRecordEntity, LogPagedAdapter.LogViewHolder> {
    private static class MergeModeHolder {
        boolean mergeMode = false;
    }

    private final MergeModeHolder mergeModeHolder;

    private static DiffUtil.ItemCallback<LogRecordEntity> createDiffCallback(final MergeModeHolder holder) {
        return new DiffUtil.ItemCallback<LogRecordEntity>() {
            @Override
            public boolean areItemsTheSame(@NonNull LogRecordEntity oldItem, @NonNull LogRecordEntity newItem) {
                if (holder.mergeMode) {
                    return oldItem.frameId == newItem.frameId
                            && oldItem.isExtended == newItem.isExtended
                            && oldItem.type.equals(newItem.type);
                } else {
                    return oldItem.id == newItem.id;
                }
            }

            @Override
            public boolean areContentsTheSame(@NonNull LogRecordEntity oldItem, @NonNull LogRecordEntity newItem) {
                return oldItem.id == newItem.id
                        && oldItem.frameId == newItem.frameId
                        && oldItem.isExtended == newItem.isExtended
                        && oldItem.isRtr == newItem.isRtr
                        && oldItem.dlc == newItem.dlc
                        && oldItem.type.equals(newItem.type)
                        && oldItem.count == newItem.count
                        && oldItem.timestamp == newItem.timestamp
                        && oldItem.interval == newItem.interval
                        && oldItem.isStale == newItem.isStale
                        && (oldItem.dataStr == null ? newItem.dataStr == null : oldItem.dataStr.equals(newItem.dataStr));
            }

            @Nullable
            @Override
            public Object getChangePayload(@NonNull LogRecordEntity oldItem, @NonNull LogRecordEntity newItem) {
                if (oldItem.timestamp != newItem.timestamp
                        || oldItem.count != newItem.count
                        || oldItem.interval != newItem.interval
                        || (oldItem.dataStr == null ? newItem.dataStr != null : !oldItem.dataStr.equals(newItem.dataStr))
                        || oldItem.dlc != newItem.dlc
                        || oldItem.isStale != newItem.isStale) {
                    return "content_update";
                }
                return null;
            }
        };
    }

    private Context context;
    private OnItemClickListener clickListener;

    public LogPagedAdapter(Context context) {
        this(context, new MergeModeHolder());
    }

    private LogPagedAdapter(Context context, MergeModeHolder holder) {
        super(createDiffCallback(holder));
        this.mergeModeHolder = holder;
        this.context = context;
    }

    public void setMergeMode(boolean mergeMode) {
        if (mergeModeHolder.mergeMode != mergeMode) {
            mergeModeHolder.mergeMode = mergeMode;
            notifyDataSetChanged();
        }
    }

    public boolean isMergeMode() {
        return mergeModeHolder.mergeMode;
    }

    @NonNull
    @Override
    public LogViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(context).inflate(R.layout.item_log, parent, false);
        return new LogViewHolder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull LogViewHolder holder, int position) {
        LogRecordEntity item = getItem(position);
        if (item == null) return;
        bindViewHolder(holder, item, null, position);
    }

    @Override
    public void onBindViewHolder(@NonNull LogViewHolder holder, int position, @NonNull java.util.List<Object> payloads) {
        LogRecordEntity item = getItem(position);
        if (item == null) return;
        if (payloads != null && !payloads.isEmpty()) {
            String payload = (String) payloads.get(0);
            if ("content_update".equals(payload)) {
                bindContentUpdate(holder, item);
            } else if ("stale".equals(payload)) {
                bindStaleOnly(holder, item);
            } else {
                bindViewHolder(holder, item, payloads, position);
            }
        } else {
            bindViewHolder(holder, item, payloads, position);
        }
    }

    private void bindContentUpdate(@NonNull LogViewHolder holder, LogRecordEntity item) {
        holder.tvTime.setText(formatTime(item.timestamp));
        holder.tvCount.setText(item.count > 1 ? "x" + item.count : "-");
        holder.tvInterval.setText(formatInterval(item.interval));
        holder.tvDlc.setText("LEN:" + item.dlc);
        holder.tvData.setText(item.dataStr);

        int textColor;
        int bgResId;
        if (item.isStale) {
            textColor = R.color.red;
            bgResId = R.drawable.bg_stale_pill;
        } else if ("TX".equals(item.type)) {
            textColor = R.color.orange;
            bgResId = R.drawable.bg_tx_pill;
        } else {
            textColor = R.color.green;
            bgResId = R.drawable.bg_rx_pill;
        }
        holder.tvType.setTextColor(context.getColor(textColor));
        holder.tvType.setBackgroundResource(bgResId);
    }

    private void bindStaleOnly(@NonNull LogViewHolder holder, LogRecordEntity item) {
        int textColor;
        int bgResId;
        if (item.isStale) {
            textColor = R.color.red;
            bgResId = R.drawable.bg_stale_pill;
        } else if ("TX".equals(item.type)) {
            textColor = R.color.orange;
            bgResId = R.drawable.bg_tx_pill;
        } else {
            textColor = R.color.green;
            bgResId = R.drawable.bg_rx_pill;
        }
        holder.tvType.setTextColor(context.getColor(textColor));
        holder.tvType.setBackgroundResource(bgResId);
    }

    private void bindViewHolder(@NonNull LogViewHolder holder, LogRecordEntity item, @Nullable java.util.List<Object> payloads, int position) {
        holder.tvIndex.setText(String.valueOf(position + 1));
        holder.tvTime.setText(formatTime(item.timestamp));
        holder.tvInterval.setText(formatInterval(item.interval));
        holder.tvCount.setText(item.count > 1 ? "x" + item.count : "-");
        holder.tvType.setText(item.type);

        int textColor;
        int bgResId;
        if (item.isStale) {
            textColor = R.color.red;
            bgResId = R.drawable.bg_stale_pill;
        } else if ("TX".equals(item.type)) {
            textColor = R.color.orange;
            bgResId = R.drawable.bg_tx_pill;
        } else {
            textColor = R.color.green;
            bgResId = R.drawable.bg_rx_pill;
        }
        holder.tvType.setTextColor(context.getColor(textColor));
        holder.tvType.setBackgroundResource(bgResId);

        holder.tvId.setText(formatId(item.frameId, item.isExtended)
                + com.smalleryuan.pcan.entity.MergedItem.channelSuffix(item.channel));
        holder.tvFrameType.setText(item.isExtended ? "EXT" : "STD");
        holder.tvDlc.setText("LEN:" + item.dlc);
        holder.tvData.setText(item.dataStr);

        holder.itemView.setOnClickListener(v -> {
            if (clickListener != null) {
                clickListener.onItemClick(item, position);
            }
        });
    }

    private String formatTime(long timestamp) {
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("HH:mm:ss:SSS", java.util.Locale.US);
        sdf.setTimeZone(java.util.TimeZone.getDefault());
        return sdf.format(new java.util.Date(timestamp));
    }

    private String formatInterval(long interval) {
        if (interval < 1000) {
            return interval + "us";
        } else {
            return String.format("%.1fms", interval / 1000.0);
        }
    }

    private String formatId(int id, boolean isExtended) {
        return "0x" + Integer.toHexString(id).toUpperCase();
    }

    public void setOnItemClickListener(OnItemClickListener listener) {
        this.clickListener = listener;
    }

    public interface OnItemClickListener {
        void onItemClick(LogRecordEntity item, int position);
    }

    public static class LogViewHolder extends RecyclerView.ViewHolder {
        TextView tvIndex, tvId, tvTime, tvInterval, tvCount, tvType, tvFrameType, tvDlc, tvData;

        public LogViewHolder(@NonNull View itemView) {
            super(itemView);
            tvIndex = itemView.findViewById(R.id.tv_index);
            tvId = itemView.findViewById(R.id.tv_id);
            tvTime = itemView.findViewById(R.id.tv_time);
            tvInterval = itemView.findViewById(R.id.tv_interval);
            tvCount = itemView.findViewById(R.id.tv_count);
            tvType = itemView.findViewById(R.id.tv_type);
            tvFrameType = itemView.findViewById(R.id.tv_frame_type);
            tvDlc = itemView.findViewById(R.id.tv_dlc);
            tvData = itemView.findViewById(R.id.tv_data);
        }
    }
}
