module top(input clk, input reset, input [127:0] stimulus, output [255:0] observed);
  reg [7:0] file [0:15];
  reg [7:0] count;
  wire [7:0] a = file[stimulus[3:0]], b = file[stimulus[7:4]];
  reg [7:0] y;
  always @* begin
    case (stimulus[10:8])
      0: y = a+b;
      1: y = a-b;
      2: y = a & b;
      3: y = a | b;
      4: y = a ^ b;
      5: y = a << b[2:0];
      6: y = $signed(a) >>> b[2:0];
      7: y = $signed(a) < $signed(b);
      default: y = 0;
    endcase
  end
  integer i;
  always @(posedge clk) begin
    if (reset) begin
      count <= 0;
      for (i=0; i<16; i=i+1) file[i] <= 0;
    end else begin
      if (stimulus[11]) file[stimulus[15:12]] <= stimulus[23:16];
      if (stimulus[24]) count <= count + (stimulus[25] ? -1 : 1);
    end
  end
  assign observed = reset ? 0 : {count, a, b, y};
endmodule
