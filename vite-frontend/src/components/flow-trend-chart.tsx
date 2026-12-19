import {
  CartesianGrid,
  Line,
  LineChart,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from "recharts";

interface FlowTrendPoint {
  time: string;
  flow: number;
}

interface FlowTrendChartProps {
  data: FlowTrendPoint[];
  formatFlow: (value: number) => string;
}

export default function FlowTrendChart({
  data,
  formatFlow,
}: FlowTrendChartProps) {
  return (
    <ResponsiveContainer width="100%" height="100%">
      <LineChart data={data}>
        <CartesianGrid strokeDasharray="3 3" className="opacity-30" />
        <XAxis
          dataKey="time"
          tick={{ fontSize: 12 }}
          tickLine={false}
          axisLine={{ stroke: "#e5e7eb", strokeWidth: 1 }}
        />
        <YAxis
          tick={{ fontSize: 12 }}
          tickLine={false}
          axisLine={{ stroke: "#e5e7eb", strokeWidth: 1 }}
          tickFormatter={(value) => {
            if (value === 0) return "0";
            if (value < 1024) return `${value}B`;
            if (value < 1024 * 1024) return `${(value / 1024).toFixed(1)}K`;
            if (value < 1024 * 1024 * 1024) {
              return `${(value / (1024 * 1024)).toFixed(1)}M`;
            }
            return `${(value / (1024 * 1024 * 1024)).toFixed(1)}G`;
          }}
        />
        <Tooltip
          content={({ active, payload, label }) => {
            if (!active || !payload?.length) return null;

            return (
              <div className="bg-white dark:bg-default-100 border border-default-200 rounded-lg shadow-lg p-3">
                <p className="font-medium text-foreground">{`时间: ${label}`}</p>
                <p className="text-primary">
                  {`流量: ${formatFlow((payload[0]?.value as number) || 0)}`}
                </p>
              </div>
            );
          }}
        />
        <Line
          type="monotone"
          dataKey="flow"
          stroke="#8b5cf6"
          strokeWidth={3}
          dot={false}
          activeDot={{ r: 4, stroke: "#8b5cf6", strokeWidth: 2, fill: "#fff" }}
        />
      </LineChart>
    </ResponsiveContainer>
  );
}
