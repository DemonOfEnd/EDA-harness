module top(input clk, input reset, input [127:0] stimulus, output [255:0] observed);
  wire [31:0] pc, address, wdata, wb;
  wire [4:0] rd;
  wire [3:0] wmask;
  wire valid, trap, retire;
  rv32 core(clk, reset, stimulus[31:0], stimulus[63:32], !stimulus[64],
            pc, valid, address, wdata, wmask, trap, retire, rd, wb);
  assign observed = reset ? 0 : {retire, trap, valid, wmask, wdata, address, wb, 3'b0, rd, pc};
endmodule
