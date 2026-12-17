module full_adder(input a, b, cin, output sum, cout);
  wire propagate = a ^ b;
  assign sum = propagate ^ cin;
  assign cout = (a & b) | (propagate & cin);
endmodule

module top(input clk, input reset, input [127:0] stimulus, output [255:0] observed);
  wire [7:0] a = stimulus[7:0], b = stimulus[15:8];
  wire [8:0] carry;
  wire [7:0] sum;
  assign carry[0] = stimulus[16];
  genvar i;
  generate for (i=0; i<8; i=i+1) begin: bit_adder
    full_adder fa(a[i], b[i], carry[i], sum[i], carry[i+1]);
  end endgenerate
  reg [7:0] q;
  wire [7:0] mux_y = stimulus[18] ? (stimulus[17] ? q : sum) : (stimulus[17] ? b : a);
  always @(posedge clk) begin
    if (reset) q <= 0;
    else if (stimulus[19]) q <= mux_y;
  end
  assign observed = reset ? 0 : {q, mux_y, carry[1], carry[8], sum};
endmodule
