// Single master SoC. The host can write the 32-word boot program only during reset.
// Timer status is polled via MMIO. No privileged interrupt controller is required.
module top(input clk, input reset, input [127:0] stimulus, output [255:0] observed);
  reg [31:0] boot [0:31];
  always @(posedge clk) if (reset && stimulus[37]) boot[stimulus[36:32]] <= stimulus[31:0];
  wire [31:0] pc, address, wdata, wb, rdata, gpio, timer;
  wire [4:0] rd;
  wire [3:0] wmask;
  wire valid, trap, retire, ready, hit, irq;
  wire [31:0] insn = (pc < 128) ? boot[pc[6:2]] : 0;
  rv32 core(clk, reset, insn, rdata, ready, pc, valid, address, wdata, wmask, trap, retire, rd, wb);
  memory_system mem(clk, reset, valid, address, wdata, wmask, ready, rdata, hit, gpio, timer, irq);
  assign observed = reset ? 0 :
    {irq, hit, ready, timer, gpio, rdata, 1'b0, retire, trap, valid, wmask, wdata, address, wb, 3'b0, rd, pc};
endmodule
