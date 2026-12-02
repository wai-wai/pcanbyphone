package com.smalleryuan.pcan.adapter;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;

import com.smalleryuan.pcan.R;
import com.smalleryuan.pcan.entity.MergedItem;

import java.util.ArrayList;
import java.util.List;

public class MergedAdapter extends RecyclerView.Adapter<MergedAdapter.MergedViewHolder> {
    private List<MergedItem> items = new ArrayList<>();
    private OnItemClickListener clickListener;
    private boolean mergeMode = true;
    private boolean showJ1939 = false;

    public void setMergeMode(boolean mergeMode) {
        this.mergeMode = mergeMode;
    }

    /**
     * 更新指定帧的数据，触发部分刷新（不移动位置）
     * @param frameId 帧ID
     * @param isExtended 是否扩展帧
     * @param type 类型 (RX/TX)
     * @return 是否找到并更新了该帧
     */
    public boolean updateItem(int frameId, boolean isExtended, String type, int channel) {
        for (int i = 0; i < items.size(); i++) {
            MergedItem item = items.get(i);
            if (item.frameId == frameId && item.isExtended == isExtended
                    && item.type.equals(type) && item.channel == channel) {
                notifyItemChanged(i, "update");
                return true;
            }
        }
        return false;
    }

    @NonNull
    @Override
    public MergedViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(context).inflate(R.layout.item_log, parent, false);
        return new MergedViewHolder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull MergedViewHolder holder, int position) {
        MergedItem item = items.get(position);
        bindItem(holder, item, position);
    }

    @Override
    public void onBindViewHolder(@NonNull MergedViewHolder holder, int position, @NonNull List<Object> payloads) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position);
        } else {
            // 部分更新：只刷新变化的字段
            MergedItem item = items.get(position);
            holder.tvIndex.setText(String.valueOf(position + 1));
            holder.tvTime.setText(formatTime(item.timestamp));
            holder.tvInterval.setText(formatInterval(item.interval));
            holder.tvCount.setText(item.count > 1 ? "x" + item.count : "-");
            holder.tvDlc.setText("LEN:" + item.dlc);
            holder.tvData.setText(formatData(item.frameId, item.isExtended, item.dataStr));

            // stale 状态变化时更新类型颜色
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
    }

    private void bindItem(@NonNull MergedViewHolder holder, MergedItem item, int position) {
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
        holder.tvData.setText(formatData(item.frameId, item.isExtended, item.dataStr));

        holder.itemView.setOnClickListener(v -> {
            if (clickListener != null) {
                clickListener.onItemClick(item, position);
            }
        });
        holder.itemView.setOnLongClickListener(v ->
                longClickListener != null && longClickListener.onItemLongClick(item, position));
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    public void submitList(List<MergedItem> newItems) {
        DiffUtil.DiffResult diffResult = DiffUtil.calculateDiff(new DiffUtil.Callback() {
            @Override
            public int getOldListSize() {
                return items.size();
            }

            @Override
            public int getNewListSize() {
                return newItems.size();
            }

            @Override
            public boolean areItemsTheSame(int oldItemPosition, int newItemPosition) {
                MergedItem oldItem = items.get(oldItemPosition);
                MergedItem newItem = newItems.get(newItemPosition);
                return oldItem.frameId == newItem.frameId
                        && oldItem.isExtended == newItem.isExtended
                        && oldItem.type.equals(newItem.type)
                        && oldItem.channel == newItem.channel;
            }

            @Override
            public boolean areContentsTheSame(int oldItemPosition, int newItemPosition) {
                MergedItem oldItem = items.get(oldItemPosition);
                MergedItem newItem = newItems.get(newItemPosition);
                return oldItem.timestamp == newItem.timestamp
                        && oldItem.count == newItem.count
                        && oldItem.interval == newItem.interval
                        && oldItem.isStale == newItem.isStale
                        && (oldItem.dataStr == null ? newItem.dataStr == null : oldItem.dataStr.equals(newItem.dataStr));
            }
        });

        items = new ArrayList<>(newItems);
        diffResult.dispatchUpdatesTo(this);
    }

    public void setOnItemClickListener(OnItemClickListener listener) {
        this.clickListener = listener;
    }

    /** J1939 显示模式：扩展帧 ID 列显示 PGN 名称，数据列尾追加 SA */
    public void setShowJ1939(boolean enabled) {
        if (showJ1939 != enabled) {
            showJ1939 = enabled;
            notifyDataSetChanged();
        }
    }

    public interface OnItemClickListener {
        void onItemClick(MergedItem item, int position);
    }

    public interface OnItemLongClickListener {
        boolean onItemLongClick(MergedItem item, int position);
    }

    public void setOnItemLongClickListener(OnItemLongClickListener listener) {
        this.longClickListener = listener;
    }

    private OnItemLongClickListener longClickListener;

    private Context context;
    // 仅在主线程 onBindViewHolder 中使用，SimpleDateFormat 非线程安全但此处单线程访问
    private final java.text.SimpleDateFormat timeFormat =
            new java.text.SimpleDateFormat("HH:mm:ss:SSS", java.util.Locale.US);

    public MergedAdapter(Context context) {
        this.context = context;
    }

    private String formatTime(long timestamp) {
        timeFormat.setTimeZone(java.util.TimeZone.getDefault());
        return timeFormat.format(new java.util.Date(timestamp));
    }

    private String formatInterval(long interval) {
        if (interval < 1000) {
            return interval + "us";
        } else {
            return String.format("%.1fms", interval / 1000.0);
        }
    }

    private String formatId(int id, boolean isExtended) {
        if (showJ1939 && isExtended) {
            return com.smalleryuan.pcan.j1939.J1939Decoder.shortSummary(id);
        }
        return "0x" + Integer.toHexString(id).toUpperCase();
    }

    private String formatData(int frameId, boolean isExtended, String dataStr) {
        String base = dataStr != null ? dataStr : "";
        if (showJ1939 && isExtended) {
            com.smalleryuan.pcan.j1939.J1939Decoder.Info info =
                    com.smalleryuan.pcan.j1939.J1939Decoder.decode(frameId);
            String saName = com.smalleryuan.pcan.j1939.J1939Decoder.saName(info.sa);
            base += String.format(" SA:%02X%s", info.sa, saName.isEmpty() ? "" : "(" + saName + ")");
        }
        return base;
    }

    public static class MergedViewHolder extends RecyclerView.ViewHolder {
        TextView tvIndex, tvId, tvTime, tvInterval, tvCount, tvType, tvFrameType, tvDlc, tvData;

        public MergedViewHolder(@NonNull View itemView) {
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
