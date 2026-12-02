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
import com.smalleryuan.pcan.entity.LogRecordEntity;

import java.util.ArrayList;
import java.util.List;

public class LiveListAdapter extends RecyclerView.Adapter<LiveListAdapter.LogViewHolder> {
    private List<LogRecordEntity> items = new ArrayList<>();
    private OnItemClickListener clickListener;
    private OnItemLongClickListener longClickListener;
    private Context context;
    // J1939 显示模式：扩展帧的 ID 列显示 PGN 名称，数据列尾追加 SA
    private boolean showJ1939 = false;
    // 仅在主线程 onBindViewHolder 中使用，SimpleDateFormat 非线程安全但此处单线程访问
    private final java.text.SimpleDateFormat timeFormat =
            new java.text.SimpleDateFormat("HH:mm:ss:SSS", java.util.Locale.US);

    public LiveListAdapter(Context context) {
        this.context = context;
    }

    public void submitList(List<LogRecordEntity> newItems) {
        int oldSize = items.size();
        int newSize = newItems.size();

        // 快路径：新列表前缀与旧列表完全一致（环形缓冲未溢出的追加场景），
        // 只需插入新增部分，跳过主线程上 O(n²) 的 DiffUtil 计算
        if (oldSize > 0 && newSize > oldSize) {
            boolean appendOnly = true;
            for (int i = 0; i < oldSize; i++) {
                if (items.get(i) != newItems.get(i)) {
                    appendOnly = false;
                    break;
                }
            }
            if (appendOnly) {
                for (int i = oldSize; i < newSize; i++) {
                    items.add(newItems.get(i));
                }
                notifyItemRangeInserted(oldSize, newSize - oldSize);
                return;
            }
        }

        DiffUtil.Callback diffCallback = new DiffUtil.Callback() {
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
                // 用 tempId 作为唯一标识（数据库写入前自增 id 都是 0）
                return items.get(oldItemPosition).tempId == newItems.get(newItemPosition).tempId;
            }

            @Override
            public boolean areContentsTheSame(int oldItemPosition, int newItemPosition) {
                LogRecordEntity oldItem = items.get(oldItemPosition);
                LogRecordEntity newItem = newItems.get(newItemPosition);
                return oldItem.frameId == newItem.frameId
                        && oldItem.isExtended == newItem.isExtended
                        && oldItem.dlc == newItem.dlc
                        && oldItem.type.equals(newItem.type)
                        && oldItem.count == newItem.count
                        && oldItem.timestamp == newItem.timestamp
                        && oldItem.interval == newItem.interval
                        && oldItem.isStale == newItem.isStale
                        && (oldItem.dataStr == null ? newItem.dataStr == null : oldItem.dataStr.equals(newItem.dataStr));
            }
        };
        DiffUtil.DiffResult diffResult = DiffUtil.calculateDiff(diffCallback);

        items = new ArrayList<>(newItems);
        diffResult.dispatchUpdatesTo(this);
    }

    @NonNull
    @Override
    public LogViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(context).inflate(R.layout.item_log, parent, false);
        return new LogViewHolder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull LogViewHolder holder, int position) {
        LogRecordEntity item = items.get(position);
        if (item == null) return;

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

        holder.tvId.setText(formatId(item.frameId, item.isExtended, showJ1939)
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

    public void setOnItemClickListener(OnItemClickListener listener) {
        this.clickListener = listener;
    }

    public void setShowJ1939(boolean enabled) {
        if (showJ1939 != enabled) {
            showJ1939 = enabled;
            notifyDataSetChanged();
        }
    }

    public interface OnItemClickListener {
        void onItemClick(LogRecordEntity item, int position);
    }

    public interface OnItemLongClickListener {
        boolean onItemLongClick(LogRecordEntity item, int position);
    }

    public void setOnItemLongClickListener(OnItemLongClickListener listener) {
        this.longClickListener = listener;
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

    private String formatId(int id, boolean isExtended, boolean j1939) {
        if (j1939 && isExtended) {
            // J1939 模式：ID 列显示 PGN + 名称（原始ID见弹窗）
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
