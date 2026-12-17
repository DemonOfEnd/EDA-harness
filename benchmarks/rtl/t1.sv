// Logical counterparts of the transistor fixtures. Gate primitives are synthesizable.
module top(input clk, input reset, input [127:0] stimulus, output [255:0] observed);
  wire a = stimulus[0], b = stimulus[1];
  wire inv_y, nand_y, nor_y, xor_y;
  not inv0(inv_y, a);
  nand nand0(nand_y, a, b);
  nor nor0(nor_y, a, b);
  xor xor0(xor_y, a, b);
  assign observed = {xor_y, nor_y, nand_y, inv_y};
endmodule
