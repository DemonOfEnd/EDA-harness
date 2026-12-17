module top(input clk, input reset, input [127:0] stimulus, output [255:0] observed);
  wire [31:0] rdata, gpio, timer;
  wire ready, hit, irq;
  memory_system mem(clk, reset, stimulus[68], stimulus[31:0], stimulus[63:32], stimulus[67:64],
                    ready, rdata, hit, gpio, timer, irq);
  assign observed = reset ? 0 : {irq, hit, ready, timer, gpio, rdata};
endmodule
